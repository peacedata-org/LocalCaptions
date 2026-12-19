package org.localcaptions.core

enum class Retention(val label: String, private val days: Int) {
    WEEK("1 неделя", 7), MONTH("1 месяц", 30), YEAR("1 год", 365), ALWAYS("Всегда", 0);
    fun expired(ended: Long, now: Long) = days != 0 && ended <= now - days * 86_400_000L
}

data class HistorySize(val id: String, val ended: Long, val textBytes: Long, val voiceBytes: Long)
data class HistoryPurge(val conversations: List<String>, val voices: List<String>)

fun historyPurge(rows: List<HistorySize>, now: Long, texts: Retention, voices: Retention,
                 cap: Long = 500_000_000L): HistoryPurge {
    val (expired, kept) = rows.partition { texts.expired(it.ended, now) }
    val remaining = kept.sortedWith(compareBy<HistorySize> { it.ended }.thenBy { it.id })
    fun bytes(row: HistorySize) = row.textBytes + if (voices.expired(row.ended, now)) 0 else row.voiceBytes
    var total = remaining.sumOf(::bytes)
    val removed = expired.map { it.id }.toMutableList()
    val clear = mutableListOf<String>()
    for (row in remaining) {
        if (total > cap) { removed += row.id; total -= bytes(row) }
        else if (row.voiceBytes > 0 && voices.expired(row.ended, now)) clear += row.id
    }
    return HistoryPurge(removed, clear)
}

/** Collect only evidence attached to an actual reader voice. Strict LITE is for automatic naming,
 * not user-confirmed labelling. Both paths supply an already quality-checked vector. */
class HistorySamples {
    private val samples = mutableMapOf<String, VoiceProfile>()
    fun offerLite(id: String, evidence: LiteWindow.Decision.Evidence, model: String, version: String) {
        if (evidence.clean && !evidence.compact && !evidence.span.overlap)
            offer(id, evidence.vector, evidence.speechMs, model, version)
    }
    @Synchronized fun offer(id: String, vector: FloatArray, duration: Long, model: String, version: String) {
        val quality = ProfileQuality(duration)
        if (quality.usable && improves(id, duration))
            samples[id] = VoiceProfile(contactId = id, embedding = vector, modelId = model, modelVersion = version, quality = quality)
    }
    @Synchronized fun improves(id: String, duration: Long) =
        duration > (samples[id]?.quality?.cleanSpeechMs ?: if (samples.size < 256) 0 else Long.MAX_VALUE)
    @Synchronized fun take() = samples.toMap().also { samples.clear() }
}

/** Compare only bounded, already extracted best samples; never run inference during save. */
fun mergeHistoryVoices(lines: List<SummaryUtterance>, samples: Map<String, VoiceProfile>): List<SummaryUtterance> {
    val groups = lines.filter { it.speakerId != null }.groupBy { checkNotNull(it.speakerId) }
    val named = groups.mapValues { (id, rows) -> rows.mapNotNull { it.speakerName?.substringBefore(" · ") }.filter { it != voiceName(id) }.toSet() }
    val representatives = mutableListOf<String>()
    val redirects = mutableMapOf<String, String>()
    for (id in groups.keys.sortedByDescending { samples[it]?.quality?.cleanSpeechMs ?: 0 }) {
        val sample = samples[id]?.takeIf { it.quality.usable } ?: continue
        val best = representatives.filter { named[it] == named[id] }.mapNotNull { other ->
            sample.similarity(samples.getValue(other))?.takeIf { it > .93 }?.let { other to it }
        }.maxByOrNull { it.second }
        if (best == null) representatives += id else redirects[id] = best.first
    }
    return lines.map { line ->
        val target = redirects[line.speakerId] ?: return@map line
        line.copy(speakerId = target, speakerName = if (line.speakerName?.substringBefore(" · ") == voiceName(checkNotNull(line.speakerId))) voiceName(target) else line.speakerName)
    }
}

fun List<SummaryUtterance>.withHistoryLabels(names: Map<String, String>) = map { line ->
    names[line.speakerId]?.let { line.copy(speakerName = it) } ?: line
}
