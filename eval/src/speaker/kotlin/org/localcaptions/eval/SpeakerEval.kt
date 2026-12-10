package org.localcaptions.eval

import com.k2fsa.sherpa.onnx.*
import ai.onnxruntime.*
import java.lang.management.ManagementFactory
import java.nio.FloatBuffer
import org.localcaptions.core.*
import org.localcaptions.ml.GigaAMV4Asr
import java.io.File
import javax.sound.sampled.AudioSystem
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

fun main(args: Array<String>) {
    val data = File("eval-data/speaker")
    val models = File("app/src/main/assets/models")
    val model = args.first()
    val modelFile = when (model) {
        "campplus" -> File(models, "campplus.onnx")
        "redimnet" -> File(data, "redimnet2-plus.onnx")
        else -> error("Unknown model: $model")
    }
    val dataset = args[1]
    require(dataset == "tuning" || dataset == "held-out")
    val thresholds = args.drop(2).map(String::toDouble)
    require(thresholds.isEmpty() || thresholds.size == 8)
    val extractor = if (model == "campplus") SpeakerEmbeddingExtractor(SpeakerEmbeddingExtractorConfig.builder()
        .setModel(modelFile.path).setNumThreads(2).setDebug(false).setProvider("cpu").build()) else null
    val env = OrtEnvironment.getEnvironment()
    val ort = if (extractor == null) OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        options.setInterOpNumThreads(1)
        env.createSession(modelFile.path, options)
    } else null
    val cpu = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    println("MODEL\t$model\t${modelFile.length()}")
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
        val v = if (extractor != null) {
            val stream = extractor.createStream()
            try {
                stream.acceptWaveform(pcm, 16000); stream.inputFinished()
                check(extractor.isReady(stream))
                extractor.compute(stream)
            } finally { stream.release() }
        } else OnnxTensor.createTensor(env, FloatBuffer.wrap(pcm), longArrayOf(1, pcm.size.toLong())).use { tensor ->
            ort!!.run(mapOf("waveform" to tensor)).use { result ->
                (result[0].value as Array<*>).single() as FloatArray
            }
        }
        val norm = sqrt(v.sumOf { it.toDouble() * it })
        return FloatArray(v.size) { (v[it] / norm).toFloat() }
    }
    try {
        val indices = if (dataset == "tuning") 0..7 else 8..31
        for (index in indices) {
            val file = File(data, "conversation-$index.tsv")
            val audio = AudioSystem.getAudioInputStream(File(data, file.nameWithoutExtension + ".wav")).use { it.readAllBytes() }
            val short = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pcm = FloatArray(short.remaining()) { short.get() / 32768f }
            val window = if (thresholds.isEmpty()) LiteWindow() else LiteWindow(thresholds[0], thresholds[1], thresholds[2], thresholds[3])
            val memory = if (thresholds.isEmpty()) LiteVoiceMemory() else LiteVoiceMemory(thresholds[4], thresholds[5], thresholds[6], thresholds[7])
            val activity = mutableListOf<Pair<String, SpeechSpan>>()
            var lastMs = 0L; var next = 0
            val rows = file.readLines().map { it.split('\t') }
            // Non-overlapping complete 2-second windows within reference turns.
            // Warm up separately, then measure process CPU time (both inference threads).
            embedding(pcm.copyOfRange(0, 32000))
            for (r in rows) {
                for (start in r[0].toInt()..r[1].toInt() - 32000 step 32000) {
                    val samples = pcm.copyOfRange(start, start + 32000)
                    val before = cpu.processCpuTime
                    val vector = embedding(samples)
                    val elapsed = (cpu.processCpuTime - before) / 1e6
                    println("PAIR\t${file.nameWithoutExtension}\t${r[2]}\t$elapsed\t${vector.joinToString(",")}")
                }
            }
            val firstLabels = LongArray(rows.size) { -1 }
            val causes = rows.map { mutableMapOf<String, Int>() }
            fun countAt(endMs: Long, cause: String) {
                val turn = rows.indexOfFirst { endMs > it[0].toLong() / 16 && endMs <= it[1].toLong() / 16 }
                if (turn >= 0) causes[turn].merge(cause, 1, Int::plus)
            }
            val results = linkedMapOf<String, AsrResult>()
            val asr = GigaAMV4Asr(File(models, "gigaam-v4"))
            asr.start("eval")
            for (offset in pcm.indices step 1600) {
                val chunk = AudioChunk("eval", offset.toLong(), 16000, pcm.copyOfRange(offset, minOf(offset + 1600, pcm.size)))
                asr.acceptAudio(chunk).forEach { results[it.segmentId] = it }
                when (val d = window.accept(chunk, ::fraction, ::embedding) { _, _ -> null }) {
                    is LiteWindow.Decision.Evidence -> {
                        val id = memory.resolve(d, { false }) { (++next).toString() }
                        countAt(chunk.endMs, "window_accepted")
                        if (id == null) {
                            countAt(chunk.endMs, memory.rejection ?: "memory")
                            d.vector.fill(0f); memory.deactivate(); continue
                        }
                        countAt(chunk.endMs, "resolved")
                        lastMs = chunk.endMs; activity += id to d.span; d.vector.fill(0f)
                        rows.forEachIndexed { i, r ->
                            if (firstLabels[i] < 0 && d.span.startMs < r[1].toLong() / 16 && d.span.endMs > r[0].toLong() / 16)
                                firstLabels[i] = chunk.endMs - r[0].toLong() / 16
                        }
                    }
                    LiteWindow.Decision.Wait -> if (chunk.endMs - lastMs > 15_000) memory.deactivate()
                    LiteWindow.Decision.Reject -> countAt(chunk.endMs, window.rejection ?: "rejected")
                }
            }
            asr.flush().forEach { results[it.segmentId] = it }
            asr.close()
            val activities = activity.map { (id, span) -> SpeakerActivity(id, span.startMs, span.endMs) }
            val aligner = CaptionAligner.lite()
            for (baseline in listOf(true, false)) {
            val captions = results.values.flatMap {
                aligner.align(if (baseline) it.copy(emissionWordTimings = false) else it, activities)
            }
            val turnCauses = causes.map { it.toMutableMap() }
            val prefix = if (baseline) "BASE_" else ""
            // Score the time occupied by displayed captions intersecting reference speech turns.
            // One-to-one mapping penalizes fragmentation. Silence and missing ASR text are not scored.
            val counts = linkedMapOf<String, MutableMap<String, Int>>()
            var total = 0; var labelled = 0
            val turnLabels = rows.map { mutableSetOf<String>() }
            for ((index, r) in rows.withIndex()) {
                val speaker = r[2]; val map = counts.getOrPut(speaker) { mutableMapOf() }
                for (caption in captions) {
                    val duration = (minOf(caption.endMs, r[1].toLong() / 16) -
                        maxOf(caption.startMs, r[0].toLong() / 16)).coerceAtLeast(0).toInt()
                    if (duration == 0) continue
                    total += duration
                    turnCauses[index].merge("caption_ms", duration, Int::plus)
                    if (caption.speakerId == null) {
                        val relevant = activities.filter { it.startMs < caption.endMs && it.endMs > caption.startMs }
                        val cause = when {
                            relevant.isEmpty() -> "no_evidence_ms"
                            caption.overlap || relevant.map { it.sessionSpeakerId }.distinct().size > 1 -> "competing_ms"
                            else -> "coverage_ms"
                        }
                        turnCauses[index].merge(cause, duration, Int::plus)
                    }
                    caption.speakerId?.let { id ->
                        labelled += duration; map.merge(id, duration, Int::plus); turnLabels[index] += id
                    }
                }
            }
            fun best(maps: List<Map<String, Int>>, used: Set<String>): Pair<Int, List<String?>> {
                if (maps.isEmpty()) return 0 to emptyList()
                val rest = maps.drop(1)
                val options = listOf(null to 0) + maps.first().filterKeys { it !in used }.toList()
                return options.map { (id, count) ->
                    val (score, labels) = best(rest, if (id == null) used else used + id)
                    score + count to (listOf(id) + labels)
                }.maxBy { it.first }
            }
            val (correct, labels) = best(counts.values.toList(), emptySet())
            val mapping = counts.keys.zip(labels).toMap()
            for ((index, r) in rows.withIndex()) {
                for (caption in captions) {
                    val id = caption.speakerId ?: continue
                    if (id == mapping[r[2]]) continue
                    val duration = (minOf(caption.endMs, r[1].toLong() / 16) -
                        maxOf(caption.startMs, r[0].toLong() / 16)).coerceAtLeast(0).toInt()
                    if (duration == 0) continue
                    val cause = if (mapping.values.contains(id)) "wrong_reused_ms" else "wrong_fragment_ms"
                    turnCauses[index].merge(cause, duration, Int::plus)
                    turnCauses[index].merge("wrong_captions", 1, Int::plus)
                    val start = maxOf(caption.startMs, r[0].toLong() / 16)
                    val end = minOf(caption.endMs, r[1].toLong() / 16)
                    var coveredUntil = start
                    var supported = 0
                    for (span in activities.filter { it.sessionSpeakerId == id && it.endMs > start && it.startMs < end }
                        .sortedBy { it.startMs }) {
                        val from = maxOf(start, coveredUntil, span.startMs)
                        val to = minOf(end, span.endMs)
                        if (to > from) { supported += (to - from).toInt(); coveredUntil = to }
                    }
                    turnCauses[index].merge("wrong_supported_ms", supported, Int::plus)
                    turnCauses[index].merge("wrong_extrapolated_ms", duration - supported, Int::plus)
                }
            }
            turnCauses.forEachIndexed { turn, cause ->
                println("${prefix}TURN\t${file.nameWithoutExtension}\t$turn\t${cause.entries.joinToString(",") { "${it.key}:${it.value}" }}")
            }
            val bothA = turnLabels[0].isNotEmpty() && turnLabels[2].isNotEmpty()
            val reusedA = bothA && turnLabels[0].size == 1 && turnLabels[2] == turnLabels[0]
            println("${prefix}SPEAKER\t${file.nameWithoutExtension}\t$total\t$correct\t${labelled - correct}\t${total - labelled}\t${counts.values.joinToString(",") { it.size.toString() }}\t${firstLabels.joinToString(",")}\t$bothA\t$reusedA")
            }
            memory.clear()
        }
    } finally { extractor?.release(); ort?.close(); vad.release() }
}
