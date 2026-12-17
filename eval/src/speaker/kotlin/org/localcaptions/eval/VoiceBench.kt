package org.localcaptions.eval

import java.io.File
import org.localcaptions.core.*
import org.localcaptions.ml.GigaAMV4Asr

/** Same store and streaming transitions as the phone, without worker scheduling or dropped PCM. */
private class Replay(known: List<Contact>, saved: List<VoiceProfile>, val funnel: MutableMap<String, Int>) :
    LiveCaptionSession(slotTrace = { reason, _, _, _ -> funnel.merge(reason, 1, Int::plus); Unit }) {
    init { contacts = known; profiles = saved; registry = SpeakerIdRegistry("bench"); registry.newEpoch() }
    fun step(chunk: AudioChunk, asr: GigaAMV4Asr, vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray) {
        latestMs = chunk.endMs
        asr.acceptAudio(chunk).forEach(::acceptResult)
        var tested = false; var embedded = false
        advanceLite(chunk, "campplus", "zh-en-16k-advanced-2023", { tested = true; vad(it) }, { embedded = true; funnel.merge("calls", 1, Int::plus); extract(it) })
        if (tested) funnel.merge("tested", 1, Int::plus)
        if (embedded) funnel.merge("embedded", 1, Int::plus)
    }
    fun latestActivity() = activities.lastOrNull()
    fun finish(asr: GigaAMV4Asr, extract: (FloatArray) -> FloatArray) {
        asr.flush().forEach(::acceptResult)
        finishLite { funnel.merge("calls", 1, Int::plus); extract(it) }
    }
}

internal fun voiceBench(dir: File, model: File, extract: (FloatArray) -> FloatArray, vad: (FloatArray) -> Float,
    trim: (FloatArray) -> FloatArray) {
    val views = File(dir, "enroll").listFiles()!!.sortedBy { it.name }.groupBy { it.name.split('_')[1] }
        .mapValues { (id, files) -> publicViews(id, files, extract, trim).also { require(it.isNotEmpty()) } }
    GigaAMV4Asr(model).use { asr ->
        for (row in File(dir, "sessions.tsv").readLines()) {
            val (key, speakers) = row.split('\t')
            val known = speakers.split(',').mapIndexed { i, id -> if (i == 0) Contact.self().copy(id = id) else Contact(id = id, name = id) }
            var profiles = emptyList<VoiceProfile>()
            for (c in known) for (p in views.getValue(c.id)) {
                val retained = retainedProfiles(profiles, p, if (c.isSelf) 16 else 8)
                profiles = profiles.filterNot { it.contactId == c.id } + retained
            }
            val funnel = mutableMapOf<String, Int>()
            val session = Replay(known, profiles, funnel)
            val turns = File(dir, "$key.tsv").readLines().map { r -> r.split('\t').let { it[0].toLong() until it[1].toLong() } }
            val pcm = readPcm(File(dir, "$key.wav"))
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
            asr.start("bench")
            for (i in pcm.indices step 1600) {
                val chunk = AudioChunk("bench", i.toLong(), 16000, pcm.copyOfRange(i, minOf(i + 1600, pcm.size)))
                now = chunk.endMs; session.step(chunk, asr, vad, extract)
            }
            session.finish(asr, extract)
            File(dir, "$key.out").printWriter().use { out ->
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
            println("BENCH $key")
        }
    }
}
