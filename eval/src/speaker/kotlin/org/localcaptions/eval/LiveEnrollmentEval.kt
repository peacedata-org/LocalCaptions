package org.localcaptions.eval

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem
import org.localcaptions.core.*

internal fun readPcm(file: File, seconds: Int? = null): FloatArray {
    val b = AudioSystem.getAudioInputStream(file).use { if (seconds == null) it.readAllBytes() else it.readNBytes(32000 * seconds) }
    val shorts = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(shorts.remaining()) { shorts.get() / 32768f }
}

internal fun publicViews(id: String, files: List<File>, extract: (FloatArray) -> FloatArray,
    trim: (FloatArray) -> FloatArray, minimum: Double = .55): List<VoiceProfile> {
    val takes = files.take(12).map { trim(readPcm(it, 8)) }.filter { it.size >= 24000 }.onEach(::normalizeTake)
    val ps = takes.map { VoiceProfile(contactId = id, embedding = extract(it), modelId = "campplus",
        modelVersion = "zh-en-16k-advanced-2023", quality = ProfileQuality(it.size / 16L)) }
    val keep = consistentTakes(ps, minimum)
    val ms = keep.sumOf { ps[it].quality.cleanSpeechMs }; println("LIVE enrollment kept=${keep.size}/${takes.size} ms=$ms")
    if (ms < 20000) return emptyList()
    return enrollmentViews(ps, takes, keep, extract)
}

/** Disjoint public utterances, independent enrollment, no transcript or embedding output. */
internal fun evaluateLive(dir: File, extract: (FloatArray) -> FloatArray, vad: (FloatArray) -> Float,
    trim: (FloatArray) -> FloatArray) {
    val groups = dir.listFiles()!!.sortedBy { it.name }.groupBy { it.name.substringBefore('-') }
    val contacts = groups.keys.map { Contact(id = it, name = it, isSelf = true) }
    val profiles = groups.flatMap { (id, files) ->
        publicViews(id, files, extract, trim).fold(emptyList<VoiceProfile>()) { a, p -> retainedProfiles(a, p, 16) }
    }
    val positive = mutableListOf<Float>(); val impostor = mutableListOf<Float>()
    var trials = 0; var correct = 0; var wrong = 0; var openFalse = 0; var eligible = 0
    for ((id, files) in groups.filterKeys { k -> profiles.any { it.contactId == k } }) for (file in files.slice(18..37)) {
        val pcm = readPcm(file, 5); trials++
        for (open in listOf(false, true)) {
            val known = contacts.filterNot { open && it.id == id }; val window = LiteWindow(); val memory = LiteVoiceMemory()
            val directory = LiteContacts("campplus", "zh-en-16k-advanced-2023", known, profiles)
            val slots = mutableMapOf<String, LiteContacts.Slot>(); val bound = mutableMapOf<String,String>(); var next = 0
            val labels = mutableSetOf<String>()
            for (offset in pcm.indices step 1600) {
                val chunk = AudioChunk("eval", offset.toLong(), 16000, pcm.copyOfRange(offset, minOf(offset + 1600, pcm.size)))
                val d = window.accept(chunk, vad, extract, directory::probe)
                fun revoke(track: String?) { bound.remove(track); slots[track]?.interrupt() }
                if (d is LiteWindow.Decision.Reject) { val named = memory.id in bound; revoke(memory.id); if (named) memory.deactivate(); continue }
                if (d !is LiteWindow.Decision.Evidence) continue
                if (!open) {
                    val query = VoiceProfile(contactId=id,modelId="campplus",modelVersion="zh-en-16k-advanced-2023",embedding=d.vector,quality=ProfileQuality(d.speechMs))
                    val scores = profiles.groupBy { it.contactId }.mapValues { (_, ps) -> ps.maxOf { it.similarity(query)!!.toFloat() } }
                    positive += scores.getValue(id); impostor += scores.filterKeys { it != id }.values.max(); if (d.verifiedContact != null) eligible++
                }
                val prev = memory.id
                val track = memory.resolve(d, bound::containsKey, { slots[it]?.confirmed(chunk.endMs) ?: bound[it] }) { (++next).toString() }
                if (prev != track) revoke(prev)
                if (track == null) { memory.deactivate(); continue }
                val label = directory.observe(slots.getOrPut(track) { LiteContacts.Slot() }, d, chunk.endMs)
                if (label != null) { labels += label; bound[track] = label } else bound.remove(track)
            }
            if (open && labels.isNotEmpty()) openFalse++
            if (!open) { if (id in labels) correct++; if (labels.any { it != id }) wrong++ }
        }
    }
    fun stats(values: List<Float>) = values.sorted().let { v -> listOf(0,10,50,90,100).map { v[it*(v.size-1)/100] }.toString() + " >=.60=${v.count { it >= .60f }} >=.55=${v.count { it >= .55f }}" }
    println("LIVE utterances=$trials evidence=${positive.size} verified=$eligible correct=$correct wrong=$wrong openFalse=$openFalse")
    println("LIVE target=${stats(positive)} bestImpostor=${stats(impostor)}")
}
