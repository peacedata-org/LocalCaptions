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

fun List<SummaryUtterance>.withHistoryLabels(names: Map<String, String>) = map { line ->
    names[line.speakerId]?.let { line.copy(speakerName = it, speakerId = null) } ?: line
}
