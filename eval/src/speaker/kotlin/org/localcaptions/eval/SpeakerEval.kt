package org.localcaptions.eval

import com.k2fsa.sherpa.onnx.*
import ai.onnxruntime.*
import java.lang.management.ManagementFactory
import java.nio.FloatBuffer
import org.localcaptions.core.*
import org.localcaptions.ml.GigaAMV4Asr
import org.localcaptions.ml.nemotron.*
import java.io.*
import java.net.Socket
import javax.sound.sampled.AudioSystem
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** FULL graphs executed by tools/speaker_eval.py on the host; frontend and cache are the app's code. */
private class HostEngine : Engine {
    private val socket = Socket("127.0.0.1", 18743)
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private fun run(operation: Int, size: Int, vararg arrays: FloatArray): FloatArray {
        output.writeByte(operation)
        for (array in arrays) for (v in array) output.writeFloat(v)
        output.flush()
        return FloatArray(size) { input.readFloat() }
    }
    override fun frontend(mel: FloatArray) = run(1, 13 * 512, mel)
    override fun encoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray) =
        run(2, 4328 * 8, packed, bias, cos, sin)
    override fun close() { output.writeByte(0); output.flush(); socket.close() }
}

fun main(args: Array<String>) {
    val data = File("eval-data/speaker")
    val models = File("app/src/main/assets/models")
    val model = args.first()
    val modelFile = when (model) {
        "campplus" -> File(models, "campplus.onnx")
        "redimnet" -> File(data, "redimnet2-plus.onnx")
        "full" -> File(models, "nemotron/nemotron3_diar_encoder_low_latency_fp16.tflite")
        else -> error("Unknown model: $model")
    }
    val dataset = args[1]
    require(dataset in setOf("tuning", "held-out", "enroll", "live", "bench", "sweep", "cohort"))
    val thresholds = args.drop(2).map(String::toDouble)
    require(thresholds.isEmpty() || thresholds.size == 8)
    val extractor = if (model == "campplus") SpeakerEmbeddingExtractor(SpeakerEmbeddingExtractorConfig.builder()
        .setModel(modelFile.path).setNumThreads(2).setDebug(false).setProvider("cpu").build()) else null
    val env = OrtEnvironment.getEnvironment()
    val ort = if (model == "redimnet") OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        options.setInterOpNumThreads(1)
        env.createSession(modelFile.path, options)
    } else null
    val engine = if (model == "full") HostEngine() else null
    fun floats(name: String): FloatArray = ByteBuffer.wrap(File(models, "nemotron/$name").readBytes())
        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }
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
        if (dataset == "cohort") {
            val cohort = cohortVectors(File(data, "sweep"), ::embedding)
            File(data, "campplus-v2.tsv").printWriter().use { out ->
                cohort.forEach { vector -> out.println(vector.joinToString("\t")) }
            }
            println("cohort: ${cohort.size} x ${cohort.first().size}")
            return
        }
        if (dataset in setOf("live", "bench", "sweep")) {
            val trim: (FloatArray) -> FloatArray = { pcm ->
                vad.reset()
                for (offset in pcm.indices step 512) vad.acceptWaveform(pcm.copyOfRange(offset, minOf(pcm.size, offset + 512)).copyOf(512))
                vad.flush()
                val speech = buildList<Float> {
                    while (!vad.empty()) { val s = vad.front(); if (s.samples.size >= 4000) addAll(s.samples.toList()); vad.pop() }
                }
                vad.reset(); speech.toFloatArray()
            }
            if (dataset == "live") evaluateLive(File(data, "enrollment"), ::embedding, ::fraction, trim)
            else voiceBench(File(data, dataset), File(models, "gigaam-v4"), ::embedding, ::fraction, trim)
            return
        }
        if (dataset == "enroll") { evaluateEnrollment(File(data, "enrollment"), ::embedding); return }
        val indices = if (dataset == "tuning") 0..7 else 8..31
        for (index in indices) {
            val file = File(data, "conversation-$index.tsv")
            val audio = AudioSystem.getAudioInputStream(File(data, file.nameWithoutExtension + ".wav")).use { it.readAllBytes() }
            val short = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pcm = FloatArray(short.remaining()) { short.get() / 32768f }
            val window = if (thresholds.isEmpty()) LiteWindow() else LiteWindow(thresholds[0], thresholds[1], thresholds[2], thresholds[3])
            val memory = if (thresholds.isEmpty()) LiteVoiceMemory() else LiteVoiceMemory(thresholds[4], thresholds[5], thresholds[6], thresholds[7])
            val activities = mutableListOf<SpeakerActivity>()
            var lastMs = 0L; var next = 0
            val rows = file.readLines().map { it.split('\t') }
            // Non-overlapping complete 2-second windows within reference turns.
            // Warm up separately, then measure process CPU time (both inference threads).
            if (engine == null) embedding(pcm.copyOfRange(0, 32000))
            for (r in rows.takeIf { engine == null }.orEmpty()) {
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
            fun lite(chunk: AudioChunk): List<SpeakerActivity> {
                when (val d = window.accept(chunk, ::fraction, ::embedding) { _, _ -> null }) {
                    is LiteWindow.Decision.Evidence -> {
                        val id = memory.resolve(d, { false }) { (++next).toString() }
                        d.vector.fill(0f)
                        countAt(chunk.endMs, "window_accepted")
                        if (id == null) {
                            countAt(chunk.endMs, memory.rejection ?: "memory")
                            memory.deactivate(); return emptyList()
                        }
                        countAt(chunk.endMs, "resolved")
                        lastMs = chunk.endMs
                        return listOf(SpeakerActivity(id, d.span.startMs, d.span.endMs))
                    }
                    LiteWindow.Decision.Wait -> if (chunk.endMs - lastMs > 15_000) memory.deactivate()
                    LiteWindow.Decision.Reject -> countAt(chunk.endMs, window.rejection ?: "rejected")
                }
                return emptyList()
            }
            val diarizer = engine?.let { Nemotron3Diarizer(it, MelFrontend(floats("frontend_mel128_257.bin"),
                floats("hann400.bin")), floats("silence_embeds.bin")) }
            // Same posterior-to-activity conversion as NemotronFullDiarizer, one epoch per session.
            fun full(steps: List<Step>) = steps.flatMap { fullSpeakerActivity("eval", 1, it.firstFrame * 10L, it.numFrames, it.logits) }
            var speakerNs = 0L
            fun record(nowMs: Long, block: () -> List<SpeakerActivity>) {
                val start = System.nanoTime()
                val new = block()
                speakerNs += System.nanoTime() - start
                activities += new
                for (a in new) rows.forEachIndexed { i, r ->
                    if (firstLabels[i] < 0 && a.startMs < r[1].toLong() / 16 && a.endMs > r[0].toLong() / 16)
                        firstLabels[i] = nowMs - r[0].toLong() / 16
                }
            }
            for (offset in pcm.indices step 1600) {
                val chunk = AudioChunk("eval", offset.toLong(), 16000, pcm.copyOfRange(offset, minOf(offset + 1600, pcm.size)))
                asr.acceptAudio(chunk).forEach { results[it.segmentId] = it }
                record(chunk.endMs) { diarizer?.let { full(it.push(chunk.pcm)) } ?: lite(chunk) }
            }
            diarizer?.let { record(pcm.size / 16L) { full(it.finish()) } }
            asr.flush().forEach { results[it.segmentId] = it }
            asr.close()
            println("COST\t${file.nameWithoutExtension}\t${pcm.size / 16}\t$speakerNs")
            // The app uses the LITE aligner only for captions with LITE voice evidence.
            val aligner = if (engine == null) CaptionAligner.lite() else CaptionAligner()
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
    } finally { extractor?.release(); ort?.close(); engine?.close(); vad.release() }
}
