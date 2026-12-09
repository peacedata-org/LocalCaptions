package org.localcaptions.core

import kotlin.math.sqrt

/** Shared anonymous-speaker evidence gate; VAD and embedding engines are injected. */
class LiteWindow {
    private val pcm = ArrayDeque<Float>()
    private var startMs = 0L
    private var lastDecision = 0L
    private var quietSince: Long? = null
    private val quality = EnrollmentQualityEvaluator()

    sealed interface Decision {
        data object Wait : Decision
        data object Reject : Decision
        data class Evidence(val span: SpeechSpan, val vector: FloatArray, val speechMs: Long,
            val verifiedContact: String?) : Decision
    }

    fun clear() { pcm.clear(); quietSince = null; lastDecision = 0 }

    fun accept(chunk: AudioChunk, vad: (FloatArray) -> Float, embed: (FloatArray) -> FloatArray?,
        candidate: (FloatArray, Float) -> String?): Decision {
        val energy = sqrt(chunk.pcm.sumOf { (it * it).toDouble() } / chunk.pcm.size)
        val clipping = chunk.pcm.count { kotlin.math.abs(it) >= .99f }.toFloat() / chunk.pcm.size
        if (clipping > .01f) { pcm.clear(); quietSince = null; return Decision.Reject }
        if (energy < .008) {
            if (quietSince == null) quietSince = chunk.startMs
            if (chunk.endMs - quietSince!! <= 500 && pcm.isNotEmpty()) append(chunk)
            else pcm.clear()
            return Decision.Wait
        }
        quietSince = null
        append(chunk)
        if (pcm.size < 32_000 || chunk.endMs - lastDecision < 750) return Decision.Wait
        lastDecision = chunk.endMs
        val window = pcm.toFloatArray()
        try {
            val fraction = vad(window)
            if (fraction < .7f || window.size / 16 * fraction < 1500) return Decision.Reject
            val span = SpeechSpan(startMs, chunk.endMs)
            if (!quality.evaluate(AudioChunk(chunk.sessionId, startMs * 16, 16000, window), listOf(span)).usableForProfile) {
                pcm.clear(); return Decision.Reject
            }
            val vector = embed(window) ?: return Decision.Wait
            val first = window.copyOfRange(0, 24_000)
            val last = window.copyOfRange(window.size - 24_000, window.size)
            var a: FloatArray? = null
            var b: FloatArray? = null
            var accepted = false
            try {
                val af = vad(first); val bf = vad(last)
                if (af < .8f || bf < .8f) return Decision.Reject
                a = embed(first) ?: return Decision.Reject
                b = embed(last) ?: return Decision.Reject
                if (cosine(a, b) < .90 || cosine(a, vector) < .90 || cosine(b, vector) < .90) return Decision.Reject
                val contact = candidate(a, af)?.takeIf { it == candidate(b, bf) }
                accepted = true
                return Decision.Evidence(span, vector, (window.size * 1000L / 16000 * fraction).toLong(), contact)
            } finally {
                first.fill(0f); last.fill(0f); a?.fill(0f); b?.fill(0f)
                if (!accepted) { vector.fill(0f); pcm.clear() }
            }
        } finally { window.fill(0f) }
    }

    private fun append(chunk: AudioChunk) {
        if (pcm.isEmpty()) startMs = chunk.startMs
        chunk.pcm.forEach { pcm.addLast(it) }
        while (pcm.size > 48_000) { pcm.removeFirst(); startMs = chunk.endMs - 3000 }
    }
}

fun cosine(a: FloatArray?, b: FloatArray): Double =
    if (a == null || a.size != b.size) -1.0 else a.indices.sumOf { (a[it] * b[it]).toDouble() }

/** Original single-anchor continuity, shared with the host baseline. */
class LiteVoiceMemory {
    private var anchor: FloatArray? = null
    var id: String? = null
        private set
    fun resolve(vector: FloatArray, strict: Boolean, expired: Boolean, create: () -> String): String =
        if (id == null || expired || cosine(anchor, vector) < if (strict) .94 else .90) fresh(vector, create) else id!!
    fun fresh(vector: FloatArray, create: () -> String): String {
        clear(); anchor = vector.copyOf(); return create().also { id = it }
    }
    fun clear() { anchor?.fill(0f); anchor = null; id = null }
}
