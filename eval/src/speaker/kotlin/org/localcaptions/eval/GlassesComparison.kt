package org.localcaptions.eval

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.localcaptions.core.*
import org.localcaptions.ml.ReDimNet2Embedding
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Private, local-only 16 kHz S16LE replay. No transcript or profile is written. */
internal fun compareGlasses(dir: File, ids: List<String>) {
    for (id in ids) {
        require(id.matches(Regex("[0-9]+")))
        val audio = ByteBuffer.wrap(File(dir, "$id.pcm").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val pcm = FloatArray(audio.remaining()) { audio.get() / 32768f }
        val refs = File(dir, "$id.ref").readLines().map {
            val (a, b, who) = it.split(' ')
            Interval(a.toInt(), b.toInt(), who)
        }
        val roles = File(dir, "$id.frames").readLines().map { it.split(' ')[1] }
        require(roles.size == pcm.size / 800)
        val enroll = refs.groupBy { it.who }.values.mapNotNull { turns ->
            turns.maxBy { it.end - it.start }.takeIf { it.end - it.start >= 2000 }
        }
        val held = refs.filter { r -> enroll.none { it.start < r.end + 2000 && it.end > r.start - 2000 } }
        println("recording=$id profiles=${enroll.size} held=${held.size}")
        fun bench(name: String, version: String, embed: (FloatArray) -> FloatArray) {
            val profiles = enroll.map { t ->
                val start = t.start + maxOf(0, t.end - t.start - 5000) / 2
                val v = embed(pcm.copyOfRange(start * 16, minOf(t.end, start + 5000) * 16))
                VoiceProfile(contactId = t.who, modelId = name, modelVersion = version, embedding = v,
                    quality = ProfileQuality(minOf(t.end - t.start, 5000).toLong()))
            }
            // Fixed same-length inputs for speed and closed-set accuracy, independent of tracker thresholds.
            val windows = held.filter { t -> profiles.any { it.contactId == t.who } }.flatMap { t ->
                (t.start..t.end - 2000 step 2000).map { it to t.who }
            }
            val timings = mutableListOf<Long>()
            var correct = 0
            for ((start, who) in windows) {
                val x = pcm.copyOfRange(start * 16, (start + 2000) * 16)
                val at = System.nanoTime()
                val v = embed(x)
                timings += System.nanoTime() - at
                if (profiles.maxBy { profile ->
                        val ref = profile.embedding
                        v.indices.sumOf { v[it].toDouble() * ref[it] }
                    }.contactId == who) correct++
            }
            val stream = pcm.copyOf()
            for (t in enroll) stream.fill(0f, t.start * 16, t.end * 16)
            val replay = GlassesReplay(profiles)
            val started = System.nanoTime()
            for (i in roles.indices) replay.feed(i, stream.copyOfRange(i * 800, i * 800 + 800), roles[i], name, version, embed)
            val rows = replay.finish(embed)
            val elapsed = (System.nanoTime() - started) / 1e9
            var guestMs = 0L; var right = 0L; var wrong = 0L; var falseSelf = 0L; var self = 0L; var hitSelf = 0L
            for (r in held) for (row in rows) {
                val ms = minOf(r.end.toLong(), row.endMs) - maxOf(r.start.toLong(), row.startMs)
                if (ms <= 0) continue
                if (r.who == "0") {
                    self += ms
                    if (row.speakerId == G2Owner.SELF) hitSelf += ms
                } else {
                    guestMs += ms
                    if (row.speakerId == G2Owner.SELF) falseSelf += ms
                    if (!row.uncertain && !row.overlap && row.contactId != null) {
                        if (row.contactId == r.who) right += ms else wrong += ms
                    }
                }
            }
            println("$name closed2s=$correct/${windows.size} medianUs=${timings.sorted().getOrNull(timings.size / 2)?.div(1000)} " +
                "guestMs=$guestMs correctMs=$right wrongMs=$wrong falseSelfMs=$falseSelf selfMs=$hitSelf/$self replaySec=$elapsed")
        }
        ReDimNet2Embedding(File("app/src/redim/assets/models/redimnet2-b3-vox2-lm.onnx")).use { engine ->
            bench(engine.modelId, engine.modelVersion, engine::captionVector)
        }
        val cam = SpeakerEmbeddingExtractor(SpeakerEmbeddingExtractorConfig.builder()
            .setModel("app/src/main/assets/models/campplus.onnx").setNumThreads(2).setDebug(false).setProvider("cpu").build())
        try {
            bench("campplus", "zh-en-16k-advanced-2023") { x ->
                val stream = cam.createStream()
                try {
                    stream.acceptWaveform(x, 16000); stream.inputFinished(); check(cam.isReady(stream))
                    normalizeEmbedding(cam.compute(stream))
                } finally { stream.release() }
            }
        } finally { cam.release() }
    }
}

private data class Interval(val start: Int, val end: Int, val who: String)

/** Fixed half-second probes isolate speaker attribution from ASR wording and endpoint drift. */
private class GlassesReplay(saved: List<VoiceProfile>) : LiveCaptionSession(naming = NameTracking(useHybrid = true, glassesMode = true)) {
    private val all = mutableMapOf<String, Caption>()
    init {
        contacts = saved.map { Contact(it.contactId, "test", isSelf = it.contactId == "0") }
        profiles = saved
        g2Owner = G2Owner()
    }
    fun feed(i: Int, x: FloatArray, role: String, model: String, version: String, embed: (FloatArray) -> FloatArray) {
        val start = i * 800L
        latestMs = i * 50L + 50
        val hint = SpeakerRole.entries.find { it.name == role }
        g2Owner!!.add(ExternalFrame(start, ShortArray(800), null, hint))
        if (hint != null) offerWearerHint(start / 16, if (hint == SpeakerRole.SELF) 1.0 else -1.0)
        if (i % 10 == 9) {
            g2Owner!!.vad(start + 800, 1f)
            acceptResult(AsrResult("t$i", latestMs - 500, latestMs, "test", isFinal = true))
        }
        advanceLite(AudioChunk("bench", start, 16000, x), model, version, { 1f }, embed)
        if (i % 2000 == 1999) visibleCaptions(conversation = true).forEach { all[it.id] = it }
    }
    fun finish(embed: (FloatArray) -> FloatArray): List<Caption> {
        finishLite(embed)
        visibleCaptions(conversation = true).forEach { all[it.id] = it }
        return all.values.toList()
    }
}
