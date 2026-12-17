package org.localcaptions.eval

import java.io.File
import org.localcaptions.core.*
import org.localcaptions.ml.GigaAMV4Asr

/** Same store and streaming transitions as the phone, without worker scheduling or dropped PCM. */
private class Replay(known: List<Contact>, saved: List<VoiceProfile>, val funnel: MutableMap<String, Int>, scoring: CaptionScoring) :
    LiveCaptionSession(scoring = scoring, slotTrace = { reason, _, _, _ -> funnel.merge(reason, 1, Int::plus); Unit }) {
    init { contacts = known; profiles = saved; registry = SpeakerIdRegistry("bench"); registry.newEpoch() }
    fun step(chunk: AudioChunk, asr: List<AsrResult>, vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray) {
        latestMs = chunk.endMs
        asr.forEach(::acceptResult)
        var tested = false; var embedded = false
        advanceLite(chunk, "campplus", "zh-en-16k-advanced-2023", { tested = true; vad(it) }, { embedded = true; funnel.merge("calls", 1, Int::plus); extract(it) })
        if (tested) funnel.merge("tested", 1, Int::plus)
        if (embedded) funnel.merge("embedded", 1, Int::plus)
    }
    fun latestActivity() = activities.lastOrNull()
    fun finish(asr: List<AsrResult>, extract: (FloatArray) -> FloatArray) {
        asr.forEach(::acceptResult)
        finishLite { funnel.merge("calls", 1, Int::plus); extract(it) }
    }
}

internal fun voiceBench(dir: File, model: File, extract: (FloatArray) -> FloatArray, vad: (FloatArray) -> Float,
    trim: (FloatArray) -> FloatArray, experiment: String? = null) {
    val base = experiment == "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx"
    if (experiment != null) {
        require(File(dir, "sessions.tsv").readLines().all { it.startsWith("tuning-") })
        measure(dir, extract)
    }
    val views = File(dir, "enroll").listFiles()!!.sortedBy { it.name }.groupBy { it.name.split('_')[1] }
        .mapValues { (id, files) -> publicViews(id, files, extract, trim, if (base) .25 else .55).also { require(it.isNotEmpty()) } }
    val options = if (experiment != null) {
        buildMap {
            for (cut in 36..84 step 4) for (gap in listOf(8, 12, 16)) {
                put("-$experiment-$cut-${cut - gap}", CaptionScoring(cut, edge = cut - gap, edgeMs = 1200,
                    matchFloor = if (base) .20f else .60f))
            }
        }
    } else if (dir.name == "sweep") sweepOptions(dir, extract) else if (File(dir, "switch-costs").exists()) {
        require(File(dir, "sessions.tsv").readLines().all { it.startsWith("tuning-") })
        listOf(2, 4, 6).associate { "-$it" to CaptionScoring(cutoff = 72, edge = 60, edgeMs = 1200, switchCost = it) }
    } else mapOf("" to CaptionScoring.production)
    GigaAMV4Asr(model).use { asr ->
        for (row in File(dir, "sessions.tsv").readLines()) {
            val (key, speakers) = row.split('\t')
            val known = speakers.split(',').mapIndexed { i, id -> if (i == 0) Contact.self().copy(id = id) else Contact(id = id, name = id) }
            var profiles = emptyList<VoiceProfile>()
            for (c in known) for (p in views.getValue(c.id)) {
                val retained = retainedProfiles(profiles, p, if (c.isSelf) 16 else 8)
                profiles = profiles.filterNot { it.contactId == c.id } + retained
            }
            val pcm = readPcm(File(dir, "$key.wav"))
            asr.start("bench")
            val chunks = (pcm.indices step 1600).map { i -> AudioChunk("bench", i.toLong(), 16000, pcm.copyOfRange(i, minOf(i + 1600, pcm.size))) }
            val results = chunks.map { asr.acceptAudio(it) }
            val end = asr.flush()
            val embed = if (options.size == 1) extract else cached(extract)
            val fraction = if (options.size == 1) vad else cached(vad)
            if (File(dir, "switch-costs").exists()) {
                val matcher = ContactMatcher()
                val seen = mutableSetOf<String>()
                File(dir, "$key.early").printWriter().use { out ->
                    for ((i, batch) in results.withIndex()) for (r in batch) {
                        if (r.isFinal || r.endMs - r.startMs < 1800 || !seen.add(r.segmentId)) continue
                        val v = embed(pcm.copyOfRange((r.startMs * 16).toInt(), (r.endMs * 16).toInt()))
                        val m = matcher.identify(v, "campplus", "zh-en-16k-advanced-2023", known, profiles,
                            r.endMs - r.startMs, r.endMs) ?: continue
                        if (m.margin >= .16f) out.println("${r.startMs}\t${r.endMs}\t${m.contactId}\t${m.cosineSimilarity}\t${chunks[i].endMs}")
                    }
                }
            }
            for ((suffix, scoring) in options) {
                replay(dir, key, known, profiles, scoring, suffix, chunks, results, end, fraction, embed)
            }
            println("BENCH $key")
        }
    }
}

// One session only. Check full PCM equality, not just a hash, across grid points.
private fun <T> cached(run: (FloatArray) -> T): (FloatArray) -> T {
    val cache = mutableMapOf<java.nio.FloatBuffer, T>()
    return { pcm -> cache.getOrPut(java.nio.FloatBuffer.wrap(pcm.copyOf())) { run(pcm) } }
}

// Verification diagnostic, not used to select the naming threshold.
private fun measure(dir: File, extract: (FloatArray) -> FloatArray) {
    val clips = File(dir, "enroll").listFiles()!!.sortedBy { it.name }
        .map { it.name.split('_')[1] to readPcm(it) }.filter { it.second.size >= 48000 }
    require(clips.map { it.first }.distinct().size > 1 && clips.size > clips.distinctBy { it.first }.size)
    val cpu = java.lang.management.ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    val sample = readPcm(File(dir, "tuning-00.wav")).copyOf(48000)
    repeat(5) { extract(sample) }
    val startCpu = cpu.processCpuTime
    repeat(40) { extract(sample) }
    println("CPU ms/3s=${(cpu.processCpuTime - startCpu) / 40e6}")
    val times = mutableListOf<Long>()
    val vectors = clips.map { (_, pcm) ->
        val input = pcm.copyOf(48000)
        val start = System.nanoTime()
        extract(input).also { times += System.nanoTime() - start }
    }
    val pairs = vectors.indices.flatMap { i -> (0 until i).map { j ->
        vectors[i].indices.sumOf { vectors[i][it].toDouble() * vectors[j][it] } to (clips[i].first == clips[j].first)
    } }.sortedByDescending { it.first }
    val positives = pairs.count { it.second }
    var hits = 0
    for ((i, pair) in pairs.withIndex()) {
        if (pair.second) hits++
        val far = (i + 1 - hits).toDouble() / (pairs.size - positives)
        val frr = 1.0 - hits.toDouble() / positives
        if (far >= frr) {
            println("VERIFY clips=${clips.size} eer%=${50 * (far + frr)} medianMs=${times.sorted()[times.size / 2] / 1e6}")
            break
        }
    }
}

private fun cohortVectors(dir: File, extract: (FloatArray) -> FloatArray): List<FloatArray> {
    val cohort = List(288) { index ->
        val file = File(dir, "cohort/${index.toString().padStart(3, '0')}.wav")
        normalizeEmbedding(extract(readPcm(file)))
    }
    require(cohort.all { it.size == 192 })
    return cohort
}

private fun sweepOptions(dir: File, extract: (FloatArray) -> FloatArray): Map<String, CaptionScoring> {
    val cohort = cohortVectors(dir, extract)
    val options = buildMap {
        for (width in listOf(800L, 1000L, 1200L)) for (cutoff in 72..84 step 2) for (edge in 60..80 step 4) {
            put("-edge$width-$cutoff-$edge", CaptionScoring(cutoff, edge = edge, edgeMs = width))
        }
        for (top in listOf(0, 60, cohort.size)) {
            val range = when (top) {
                0 -> 68..90
                60 -> 68..130
                else -> 68..112
            }
            for (cutoff in range step 2) for (penalty in listOf(0, 4)) {
                put("-$top-$cutoff-$penalty", CaptionScoring(cutoff, penalty, top, cohort))
            }
        }
    }
    File(dir, "grid.txt").writeText(options.keys.joinToString("\n") { it.drop(1) })
    return options
}

private fun replay(dir: File, key: String, known: List<Contact>, profiles: List<VoiceProfile>, scoring: CaptionScoring,
    suffix: String, chunks: List<AudioChunk>, results: List<List<AsrResult>>, end: List<AsrResult>,
    vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray) {
    val funnel = mutableMapOf<String, Int>()
    val session = Replay(known, profiles, funnel, scoring)
    val turns = File(dir, "$key.tsv").readLines().map { r -> r.split('\t').let { it[0].toLong() until it[1].toLong() } }
    val first = turns.map { mutableMapOf<String, Long>() }
    val evidence = linkedSetOf<SpeakerActivity>()
    val shown = mutableMapOf<String, Pair<Caption, Long>>()
    val corrections = mutableListOf<String>()
    var now = 0L
    fun label(c: Caption) = if (hasCaptionSpeaker(c.speakerId, c.uncertain, c.overlap)) c.contactId ?: c.speakerId!! else "-"
    session.onChanged = {
        session.latestActivity()?.let(evidence::add)
        for (c in session.visibleCaptions()) {
            val previous = shown[c.id]
            if (previous != null && previous.first.contactId != c.contactId) {
                val (old, start) = previous
                corrections += listOf("correction", old.startMs, old.endMs, old.contactId, start, now).joinToString("\t")
                shown.remove(c.id)
            }
            if (label(c) == "-") continue
            if (c.contactId != null) shown.putIfAbsent(c.id, c to now)
            turns.forEachIndexed { i, t ->
                if (c.startMs <= t.last && c.endMs > t.first && c.endMs > c.startMs)
                    first[i].putIfAbsent(label(c), now - t.first)
            }
        }
    }
    for ((i, chunk) in chunks.withIndex()) {
        now = chunk.endMs; session.step(chunk, results[i], vad, extract)
    }
    session.finish(end, extract)
    File(dir, "$key$suffix.out").printWriter().use { out ->
        for (a in evidence) out.println("activity\t${a.startMs}\t${a.endMs}\t${a.sessionSpeakerId}")
        first.forEachIndexed { i, labels -> labels.forEach { (id, ms) -> out.println("first\t$i\t$id\t$ms") } }
        funnel.forEach { (k, n) -> out.println("funnel\t$k\t$n") }
        // Reader's default «all» highlight is independent of LITE recognition. Its
        // anonymous palette includes uncertain tracks; owner text is grey/italic, not tinted.
        val captions = session.visibleCaptions()
        val owner = known.first().id
        val palette = captions.filter { it.speakerId != null }.associateBy { it.speakerId }
            .filterValues { it.contactId != owner }.keys
        corrections.forEach(out::println)
        for (c in captions) {
            if (c.speakerId != null && !c.speakerId.orEmpty().startsWith("pending:"))
                out.println(listOf("slot", c.startMs, c.endMs, c.speakerId).joinToString("\t"))
            val tinted = c.contactId != owner && (c.contactId != null && !c.uncertain || c.speakerId in palette)
            out.println("caption\t${c.startMs}\t${c.endMs}\t${label(c)}\t${if (tinted) 1 else 0}\t${c.text}")
        }
    }
}
