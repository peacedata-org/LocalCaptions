package org.localcaptions.eval

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem
import org.localcaptions.core.*

/** Disjoint public utterances, independent enrollment, no transcript or embedding output. */
internal fun evaluateLive(dir: File, extract: (FloatArray) -> FloatArray, vad: (FloatArray) -> Float,
    trim: (FloatArray) -> FloatArray) {
    fun read(file: File, seconds: Int): FloatArray {
        val b = AudioSystem.getAudioInputStream(file).use { it.readNBytes(32000 * seconds) }
        val shorts = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(shorts.remaining()) { shorts.get() / 32768f }
    }
    val groups = dir.listFiles()!!.sortedBy { it.name }.groupBy { it.name.substringBefore('-') }
    val contacts = groups.keys.map { Contact(id = it, name = it, isSelf = true) }
    val profiles = groups.flatMap { (id, files) ->
        val takes = files.take(12).map { trim(read(it, 8)) }.filter { it.size >= 24000 }.onEach(::normalizeTake)
        val ps = takes.map { VoiceProfile(contactId = id, embedding = extract(it), modelId = "campplus",
            modelVersion = "zh-en-16k-advanced-2023", quality = ProfileQuality(it.size / 16L)) }
        val keep = consistentTakes(ps)
        val ms = keep.sumOf { ps[it].quality.cleanSpeechMs }; println("LIVE enrollment kept=${keep.size}/${takes.size} ms=$ms")
        if (ms < 20000) return@flatMap emptyList()
        enrollmentViews(ps, takes, keep, extract).fold(emptyList<VoiceProfile>()) { a, p -> retainedProfiles(a, p, 16) }
    }
    val positive = mutableListOf<Float>(); val impostor = mutableListOf<Float>()
    var trials = 0; var correct = 0; var wrong = 0; var openFalse = 0; var eligible = 0
    for ((id, files) in groups.filterKeys { k -> profiles.any { it.contactId == k } }) for (file in files.slice(18..37)) {
        val pcm = read(file, 5); trials++
        for (open in listOf(false, true)) {
            val known = contacts.filterNot { open && it.id == id }; val window = LiteWindow(); val memory = LiteVoiceMemory()
            val matchers = mutableMapOf<String, ContactMatcher>(); val bound = mutableMapOf<String,String>(); var next = 0
            val labels = mutableSetOf<String>()
            // Same PCM and VAD on both passes; cache native inference in the caller if desired.
            for (offset in pcm.indices step 1600) {
                val chunk = AudioChunk("eval", offset.toLong(), 16000, pcm.copyOfRange(offset, minOf(offset + 1600, pcm.size)))
                val d = window.accept(chunk, vad, extract) { v, f ->
                    ContactMatcher(MatchThresholds(ordinaryMargin=.16f, excludedSimilarity=.90f, excludedMargin=.22f,
                        ordinaryObservations=1, excludedObservations=1, minimumSpeechMs=1000)).identify(v,"campplus","zh-en-16k-advanced-2023",
                        known,profiles,(1500*f).toLong(),0)?.contactId
                }
                fun revoke(track: String?) { bound.remove(track); matchers[track]?.reset() }
                if (d is LiteWindow.Decision.Reject) { revoke(memory.id); continue }
                if (d !is LiteWindow.Decision.Evidence) continue
                if (!open) {
                    val query = VoiceProfile(contactId=id,modelId="campplus",modelVersion="zh-en-16k-advanced-2023",embedding=d.vector,quality=ProfileQuality(d.speechMs))
                    val scores = profiles.groupBy { it.contactId }.mapValues { (_, ps) -> ps.maxOf { it.similarity(query)!!.toFloat() } }
                    positive += scores.getValue(id); impostor += scores.filterKeys { it != id }.values.max(); if (d.verifiedContact != null) eligible++
                }
                val prev = memory.id
                val track = memory.resolve(d, bound::containsKey, bound::get) { (++next).toString() }
                if (prev != track) revoke(prev)
                if (track == null) { memory.deactivate(); continue }
                val matcher = matchers.getOrPut(track) { ContactMatcher() }
                val match = d.verifiedContact?.let { matcher.identify(d.vector,"campplus","zh-en-16k-advanced-2023",known,profiles,d.speechMs,chunk.endMs) }
                if (d.verifiedContact == null) matcher.reset()
                if (match?.stable == true && match.contactId == d.verifiedContact) { labels += match.contactId; bound[track] = match.contactId }
                else if (bound.remove(track) != null) memory.deactivate()
            }
            if (open && labels.isNotEmpty()) openFalse++
            if (!open) { if (id in labels) correct++; if (labels.any { it != id }) wrong++ }
        }
    }
    fun stats(values: List<Float>) = values.sorted().let { v -> listOf(0,10,50,90,100).map { v[it*(v.size-1)/100] }.toString() + " >=.60=${v.count { it >= .60f }} >=.55=${v.count { it >= .55f }}" }
    println("LIVE utterances=$trials evidence=${positive.size} verified=$eligible correct=$correct wrong=$wrong openFalse=$openFalse")
    println("LIVE target=${stats(positive)} bestImpostor=${stats(impostor)}")
}
