package org.localcaptions.ml

/** Live probes may be shorter than consented enrollment samples. Never compare across model versions. */
interface SpeakerEmbedding : AutoCloseable {
    val modelId: String
    val modelVersion: String
    fun extract(samples: FloatArray, sampleRate: Int = 16000): FloatArray
    fun captionVector(samples: FloatArray): FloatArray
}
