package org.localcaptions.ml

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.sqrt

interface SpeakerEmbedding : AutoCloseable {
    val modelId: String
    val modelVersion: String
    fun extract(samples: FloatArray, sampleRate: Int = 16000): FloatArray
    fun captionVector(samples: FloatArray): FloatArray
}

/** CAM++ via Sherpa-ONNX CPU. Short/noisy/overlapping input must be rejected by the caller's quality policy. */
class SherpaEmbedding(
    modelFile: File, numThreads: Int = 2,
    override val modelId: String = "campplus",
    override val modelVersion: String = "zh-en-16k-advanced-2023",
) : SpeakerEmbedding {
    private val extractor = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(
        model = modelFile.absolutePath, numThreads = numThreads, debug = false, provider = "cpu",
    ))
    private var closed = false

    override fun extract(samples: FloatArray, sampleRate: Int): FloatArray {
        check(!closed)
        require(sampleRate > 0 && samples.size >= sampleRate * 3 / 2) { "Нужно не менее 1,5 с чистой речи" }
        return compute(samples, sampleRate)
    }

    /** Short probes for caption boundaries and corroboration, never enrollment. */
    override fun captionVector(samples: FloatArray): FloatArray {
        check(!closed)
        require(samples.size >= 11200)
        return compute(samples, 16000)
    }

    private fun compute(samples: FloatArray, sampleRate: Int): FloatArray {
        require(samples.all { it.isFinite() }) { "Invalid PCM" }
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            check(extractor.isReady(stream)) { "Недостаточно речи для голосового образца" }
            val result = extractor.compute(stream)
            val norm = sqrt(result.sumOf { it.toDouble() * it })
            check(result.isNotEmpty() && result.all { it.isFinite() } && norm > 1e-8) { "Некорректный голосовой вектор" }
            return FloatArray(result.size) { (result[it] / norm).toFloat() }
        } finally { stream.release() }
    }

    override fun close() {
        if (!closed) { closed = true; extractor.release() }
    }
}

/** Alternative experimental extractor; never mix its vectors with CAM++ profiles. */
class TitaNetEmbedding(modelFile: File, numThreads: Int = 2) : SpeakerEmbedding by SherpaEmbedding(
    modelFile, numThreads, modelId = "titanet-small", modelVersion = "sherpa-nemo-en-small-2023",
)

/** ReDimNet2-B3 speaker embedding adapter (ONNX Runtime CPU). */
class RedimnetSpeakerEmbedding(modelFile: File, numThreads: Int = 2) : SpeakerEmbedding {
    private val delegate = ReDimNet2Embedding(modelFile, numThreads)
    override val modelId: String get() = delegate.modelId
    override val modelVersion: String get() = delegate.modelVersion
    override fun extract(samples: FloatArray, sampleRate: Int): FloatArray = delegate.extract(samples, sampleRate)
    override fun captionVector(samples: FloatArray): FloatArray = delegate.captionVector(samples)
    override fun close() = delegate.close()
}

internal fun activeSpeakerModelFile(models: ModelRepository): File =
    models.optionalSpeakerModel()
        ?: models.directory("campplus").listFiles()?.firstOrNull { it.extension == "onnx" }
        ?: error("CAM++ не установлен")

internal fun activeSpeakerModelId(models: ModelRepository): String =
    if (models.optionalSpeakerModel() != null) ReDimNet2Embedding.MODEL_ID else "campplus"

internal fun openSpeakerEmbedding(models: ModelRepository, numThreads: Int = 2): SpeakerEmbedding {
    models.optionalSpeakerModel()?.let { return RedimnetSpeakerEmbedding(it, numThreads) }
    val file = models.directory("campplus").listFiles()?.firstOrNull { it.extension == "onnx" }
        ?: error("CAM++ не установлен")
    return SherpaEmbedding(file, numThreads)
}
