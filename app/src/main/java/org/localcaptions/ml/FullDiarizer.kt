package org.localcaptions.ml

import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.Environment
import java.util.Locale
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.localcaptions.core.AudioChunk
import org.localcaptions.core.SpeakerActivity
import org.localcaptions.ml.nemotron.LiteRtEngine
import org.localcaptions.ml.nemotron.MelFrontend
import org.localcaptions.ml.nemotron.Nemotron3Diarizer
import org.localcaptions.core.fullSpeakerActivity
import org.localcaptions.ml.nemotron.Step

internal fun nemotronSummary(requestedHtp: Boolean, usingHtp: Boolean, step: Step?): String {
    val encoder = when {
        usingHtp -> "HTP"
        requestedHtp -> "GPU(HTP fallback)"
        else -> "GPU"
    }
    val backend = "A=GPU B=$encoder"
    if (step == null) return backend
    return backend + String.format(Locale.ROOT, " A/B/step=%.2f/%.2f/%.2fms",
        step.frontendMs, step.encoderMs, step.totalMs)
}

interface FullDiarizer : AutoCloseable {
    fun start(sessionId: String, startMs: Long = 0)
    fun acceptAudio(chunk: AudioChunk): List<SpeakerActivity>
    fun flush(): List<SpeakerActivity>
}

/**
 * Real eight-speaker streaming Nemotron with AOSC cache + FIFO. Compile and use on one worker thread.
 * Matching Snapdragon builds prefer the FP16 HTP encoder; other devices and fallback use FP32 GPU.
 */
class NemotronFullDiarizer(private val modelDir: File, hexagon: ModelRepository.Hexagon? = null) : FullDiarizer {
    private fun backend(hexagon: ModelRepository.Hexagon? = null): Pair<Environment, LiteRtEngine> {
        // No compiler plugin directory: the HTP graph must be the AOT asset, never a JIT compile.
        val environment = if (hexagon == null) Environment.create()
            else Environment.create(mapOf(Environment.Option.DispatchLibraryDir to hexagon.libraryDir))
        try {
            val engine = LiteRtEngine(environment, modelDir, hexagon = hexagon)
            Log.i("NemotronBackend", "${engine.encoderAccelerator} encoder load ${engine.encoderCompileMs} ms")
            return environment to engine
        } catch (failure: Throwable) {
            environment.close()
            throw failure
        }
    }

    private val backend = (hexagon?.let {
        try { backend(it) }
        catch (failure: Throwable) {
            if (failure !is Exception && failure !is LinkageError) throw failure
            Log.w("NemotronBackend", "HTP initialization failed; trying GPU", failure)
            null
        }
    }) ?: try { backend() }
    catch (failure: Throwable) {
        throw IllegalStateException("Nemotron FULL не запустился на GPU. Выберите LITE или «Только текст».", failure)
    }
    private val environment = backend.first
    private val engine = backend.second
    val encoderAccelerator get() = engine.encoderAccelerator
    private val requestedHtp = hexagon != null
    private fun summary(step: Step?) = nemotronSummary(requestedHtp, encoderAccelerator == Accelerator.NPU, step)
    @Volatile private var snapshot = summary(null)
    /** Last completed streaming step; readers never access the thread-confined engine. */
    val diagnosticSummary: String get() = snapshot
    private var diarizer: Nemotron3Diarizer? = null
    private var sessionId = ""
    private var epoch = 0
    private var originMs = 0L
    private var expectedSample: Long? = null
    private var closed = false
    private var finished = false
    var lastStepDurationsMs: List<Double> = emptyList()
        private set
    /** Optional local diagnostic observer; no PCM, text or voice vectors. Disabled in normal use. */
    var onPosteriorStep: ((startMs: Long, frames: Int, logits: FloatArray) -> Unit)? = null

    override fun start(sessionId: String, startMs: Long) {
        check(!closed)
        this.sessionId = sessionId
        originMs = startMs
        expectedSample = null
        snapshot = summary(null)
        epoch++
        finished = false
        diarizer?.clearSignal()
        diarizer = newStream()
    }

    private fun newStream() = Nemotron3Diarizer(engine, MelFrontend(
        floats("frontend_mel128_257.bin"), floats("hann400.bin")), floats("silence_embeds.bin"))

    /** Called on the engine owner thread. Keep enrollment out of the conversation's speaker cache. */
    fun singleSpeaker(audio: AudioChunk): Boolean {
        val before = encoderAccelerator
        val phrase = newStream()
        return try {
            val activity = (phrase.push(audio.pcm) + phrase.finish()).flatMap { step ->
                fullSpeakerActivity(audio.sessionId, 0, audio.startMs + step.firstFrame * 10L, step.numFrames, step.logits)
            }
            activity.isNotEmpty() && activity.all { !it.overlap && it.sessionSpeakerId == activity.first().sessionSpeakerId }
        } finally {
            if (before != encoderAccelerator) snapshot = summary(null)
            phrase.clearSignal()
        }
    }

    override fun acceptAudio(chunk: AudioChunk): List<SpeakerActivity> {
        check(!closed && !finished)
        require(chunk.sessionId == sessionId)
        require(chunk.sampleRate == 16000) { "Nemotron requires 16 kHz mono PCM" }
        require(chunk.pcm.all { it.isFinite() })
        val expected = expectedSample
        require(expected == null || expected == chunk.startSample) { "PCM gap: restart speaker epoch after input discontinuity" }
        if (expected == null) originMs = chunk.startMs
        expectedSample = chunk.startSample + chunk.pcm.size
        val steps = checkNotNull(diarizer) { "Call start first" }.push(chunk.pcm)
        lastStepDurationsMs = steps.map { it.totalMs }
        return activities(steps)
    }

    override fun flush(): List<SpeakerActivity> {
        if (closed || finished || diarizer == null) return emptyList()
        finished = true
        return activities(diarizer!!.finish())
    }

    private fun activities(steps: List<Step>): List<SpeakerActivity> = buildList {
        steps.lastOrNull()?.let { snapshot = summary(it) }
        for (step in steps) {
            onPosteriorStep?.invoke(originMs + step.firstFrame * 10L, step.numFrames, step.logits.copyOf())
            addAll(fullSpeakerActivity(sessionId, epoch, originMs + step.firstFrame * 10L,
                step.numFrames, step.logits))
        }
    }.sortedWith(compareBy({ it.startMs }, { it.sessionSpeakerId }))

    private fun floats(name: String): FloatArray {
        val data = File(modelDir, name).readBytes()
        require(data.size % 4 == 0)
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buffer.remaining()).also { buffer.get(it) }
    }

    override fun close() {
        if (closed) return
        closed = true
        diarizer?.clearSignal(); diarizer = null
        try { engine.close() } finally { environment.close() }
    }
}
