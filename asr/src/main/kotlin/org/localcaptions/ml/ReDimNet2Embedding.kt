package org.localcaptions.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import org.localcaptions.core.normalizeEmbedding

/**
 * ReDimNet2-B3 (VoxCeleb2-LM, MIT) speaker embedding extractor via ONNX Runtime CPU.
 *
 * Self-contained graph (16 kHz mono float32 waveform -> 192-D L2-normalized vector), sharing the
 * same ONNX Runtime 1.32.0 dependency already used by GigaAM-v4. Never mix its vectors with
 * CAM++ profiles ([modelId] / [modelVersion] enforce strict separation in [ContactMatcher]).
 */
class ReDimNet2Embedding(
    modelFile: File,
    numThreads: Int = 2,
    override val modelId: String = MODEL_ID,
    override val modelVersion: String = MODEL_VERSION,
) : SpeakerEmbedding {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    private var closed = false

    init {
        require(modelFile.isFile) { "ReDimNet2 model not found: ${modelFile.path}" }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(numThreads); setInterOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }
        session = opts.use { env.createSession(modelFile.absolutePath, it) }
        inputName = session.inputNames.first()
        outputName = session.outputNames.first()
    }

    /** Enrollment-grade extraction (>= 1.5 s of 16 kHz mono PCM). */
    override fun extract(samples: FloatArray, sampleRate: Int): FloatArray {
        check(!closed)
        require(sampleRate == 16_000 && samples.size >= 24_000) { "Нужно не менее 1,5 с речи (16 кГц)" }
        return compute(samples)
    }

    /** Short probe for live caption tracking (>= 0.7 s of 16 kHz mono PCM), never for enrollment. */
    override fun captionVector(samples: FloatArray): FloatArray {
        check(!closed)
        require(samples.size >= 11_200) { "Слишком короткий фрагмент для ReDimNet2" }
        return compute(samples)
    }

    private fun compute(samples: FloatArray): FloatArray {
        require(samples.all { it.isFinite() }) { "Invalid PCM" }
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(samples), longArrayOf(1L, samples.size.toLong()))
        return tensor.use { input ->
            session.run(mapOf(inputName to input)).use { result ->
                val raw = (result[0].value as Array<*>).single() as FloatArray
                require(raw.size == 192)
                normalizeEmbedding(raw)
            }
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            session.close()
        }
    }

    companion object {
        const val MODEL_ID = "redimnet2-b3"
        const val MODEL_VERSION = "vox2-lm-16k-onnx"
    }
}
