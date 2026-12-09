package org.localcaptions.eval

import com.k2fsa.sherpa.onnx.*
import org.localcaptions.core.*
import java.io.File
import javax.sound.sampled.AudioSystem
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

fun main() {
    val data = File("eval-data/speaker")
    val models = File("app/src/main/assets/models")
    val extractor = SpeakerEmbeddingExtractor(SpeakerEmbeddingExtractorConfig.builder()
        .setModel(File(models, "campplus.onnx").path).setNumThreads(2).setDebug(false).setProvider("cpu").build())
    val vad = Vad(VadModelConfig.builder().setSileroVadModelConfig(SileroVadModelConfig.builder()
        .setModel(File(models, "silero/silero_vad.onnx").path).setThreshold(.5f).setWindowSize(512)
        .setMinSpeechDuration(.25f).setMinSilenceDuration(.064f).build())
        .setSampleRate(16000).setNumThreads(1).setDebug(false).setProvider("cpu").build())
    fun fraction(pcm: FloatArray): Float {
        vad.reset()
        try {
            val frames = pcm.size / 512
            return (0 until frames).count { vad.compute(pcm.copyOfRange(it * 512, (it + 1) * 512)) >= .5f }.toFloat() / frames
        } finally { vad.reset() }
    }
    fun embedding(pcm: FloatArray): FloatArray {
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(pcm, 16000); stream.inputFinished()
            check(extractor.isReady(stream))
            val v = extractor.compute(stream)
            val norm = sqrt(v.sumOf { it.toDouble() * it })
            return FloatArray(v.size) { (v[it] / norm).toFloat() }
        } finally { stream.release() }
    }
    try {
        for (file in data.listFiles()!!.filter { it.name.endsWith(".tsv") }.sorted()) {
            val audio = AudioSystem.getAudioInputStream(File(data, file.nameWithoutExtension + ".wav")).use { it.readAllBytes() }
            val short = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pcm = FloatArray(short.remaining()) { short.get() / 32768f }
            val window = LiteWindow(); val memory = LiteVoiceMemory()
            val activity = mutableListOf<Pair<String, SpeechSpan>>()
            var lastMs = 0L; var next = 0
            val rows = file.readLines().map { it.split('\t') }
            val firstLabels = LongArray(rows.size) { -1 }
            for (offset in pcm.indices step 1600) {
                val chunk = AudioChunk("eval", offset.toLong(), 16000, pcm.copyOfRange(offset, minOf(offset + 1600, pcm.size)))
                when (val d = window.accept(chunk, ::fraction, ::embedding) { _, _ -> null }) {
                    is LiteWindow.Decision.Evidence -> {
                        val id = memory.resolve(d, { false }) { (++next).toString() }
                        if (id == null) { d.vector.fill(0f); memory.deactivate(); continue }
                        lastMs = chunk.endMs; activity += id to d.span; d.vector.fill(0f)
                        rows.forEachIndexed { i, r ->
                            if (firstLabels[i] < 0 && d.span.startMs < r[1].toLong() / 16 && d.span.endMs > r[0].toLong() / 16)
                                firstLabels[i] = chunk.endMs - r[0].toLong() / 16
                        }
                    }
                    LiteWindow.Decision.Wait -> if (chunk.endMs - lastMs > 15_000) memory.deactivate()
                    else -> Unit
                }
            }
            // 100ms reference turn bins; abstain on competing evidence. One-to-one mapping penalizes fragmentation.
            val counts = linkedMapOf<String, MutableMap<String, Int>>()
            var total = 0; var labelled = 0
            val turnLabels = rows.map { mutableSetOf<String>() }
            for ((index, r) in rows.withIndex()) {
                val speaker = r[2]; val map = counts.getOrPut(speaker) { mutableMapOf() }
                for (t in r[0].toLong() / 16 + 50 until r[1].toLong() / 16 step 100) {
                    total++
                    val ids = activity.filter { t >= it.second.startMs && t < it.second.endMs }.map { it.first }.distinct()
                    if (ids.size == 1) {
                        labelled++; map.merge(ids.single(), 1, Int::plus); turnLabels[index] += ids.single()
                    }
                }
            }
            fun best(maps: List<Map<String, Int>>, used: Set<String>): Int {
                if (maps.isEmpty()) return 0
                val rest = maps.drop(1)
                return maxOf(best(rest, used), maps.first().filterKeys { it !in used }.maxOfOrNull { (id, count) -> count + best(rest, used + id) } ?: 0)
            }
            val correct = best(counts.values.toList(), emptySet())
            val bothA = turnLabels[0].isNotEmpty() && turnLabels[2].isNotEmpty()
            val reusedA = bothA && turnLabels[0].size == 1 && turnLabels[2] == turnLabels[0]
            println("SPEAKER\t${file.nameWithoutExtension}\t$total\t$correct\t${labelled - correct}\t${total - labelled}\t${counts.values.joinToString(",") { it.size.toString() }}\t${firstLabels.joinToString(",")}\t$bothA\t$reusedA")
            memory.clear()
        }
    } finally { extractor.release(); vad.release() }
}
