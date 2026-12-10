package org.localcaptions.core

import kotlin.math.sqrt

/** Shared anonymous-speaker evidence gate; VAD and embedding engines are injected. */
class LiteWindow(private val betweenMin: Double = .55, private val withinMin: Double = .70,
    private val cleanBetweenMin: Double = .70, private val cleanWithinMin: Double = .82) {
    private val pcm = ArrayDeque<Float>()
    private var startMs = 0L
    private var lastDecision = 0L
    private var quietSince: Long? = null
    private val quality = EnrollmentQualityEvaluator()

    sealed interface Decision {
        data object Wait : Decision
        data object Reject : Decision
        data class Evidence(val span: SpeechSpan, val vector: FloatArray, val speechMs: Long,
            val verifiedContact: String?, val strict: Boolean, val clean: Boolean) : Decision
    }

    var rejection: String? = null
        private set

    private fun reject(reason: String): Decision { rejection = reason; return Decision.Reject }

    fun clear() { pcm.clear(); quietSince = null; lastDecision = 0 }

    fun accept(chunk: AudioChunk, vad: (FloatArray) -> Float, embed: (FloatArray) -> FloatArray?,
        candidate: (FloatArray, Float) -> String?): Decision {
        rejection = null
        val energy = sqrt(chunk.pcm.sumOf { (it * it).toDouble() } / chunk.pcm.size)
        val clipping = chunk.pcm.count { kotlin.math.abs(it) >= .99f }.toFloat() / chunk.pcm.size
        if (clipping > .01f) { pcm.clear(); quietSince = null; return reject("clipping") }
        if (energy < .003) {
            if (quietSince == null) quietSince = chunk.startMs
            if (chunk.endMs - quietSince!! <= 800 && pcm.isNotEmpty()) append(chunk)
            else pcm.clear()
            return Decision.Wait
        }
        quietSince = null
        append(chunk)
        if (pcm.size < 32_000 || chunk.endMs - lastDecision < 400) return Decision.Wait
        lastDecision = chunk.endMs
        val window = pcm.toFloatArray()
        try {
            val fraction = vad(window)
            if (fraction < .55f || window.size / 16 * fraction < 1000) return reject("vad")
            val span = SpeechSpan(startMs, chunk.endMs)
            if (!quality.evaluate(AudioChunk(chunk.sessionId, startMs * 16, 16000, window), listOf(span)).usableForProfile) {
                return reject("quality")
            }
            val vector = embed(window) ?: return Decision.Wait
            val first = window.copyOfRange(0, 24_000)
            val last = window.copyOfRange(window.size - 24_000, window.size)
            var a: FloatArray? = null
            var b: FloatArray? = null
            var accepted = false
            try {
                val af = vad(first); val bf = vad(last)
                if (af < .55f || bf < .55f) return reject("vad")
                a = embed(first) ?: return reject("embedding")
                b = embed(last) ?: return reject("embedding")
                val between = cosine(a, b)
                val within = minOf(cosine(a, vector), cosine(b, vector))
                if (between < betweenMin || within < withinMin) return reject("consistency")
                // Naming retains the original gate. Memory seeds/updates use stronger evidence
                // than anonymous colour; a VAD/embedding consistency check is not an overlap detector.
                val strict = fraction >= .7f && window.size / 16 * fraction >= 1500 && af >= .8f && bf >= .8f &&
                    between >= .90 && within >= .90
                val clean = window.size / 16 * fraction >= 1300 && af >= .55f && bf >= .55f &&
                    between >= cleanBetweenMin && within >= cleanWithinMin
                val contact = if (strict) candidate(a, af)?.takeIf { it == candidate(b, bf) } else null
                accepted = true
                return Decision.Evidence(span, vector, (window.size * 1000L / 16000 * fraction).toLong(), contact, strict, clean)
            } finally {
                first.fill(0f); last.fill(0f); a?.fill(0f); b?.fill(0f)
                if (!accepted) vector.fill(0f)
            }
        } finally { window.fill(0f) }
    }

    private fun append(chunk: AudioChunk) {
        if (pcm.isEmpty()) startMs = chunk.startMs
        chunk.pcm.forEach { pcm.addLast(it) }
        while (pcm.size > 36_000) { pcm.removeFirst(); startMs = chunk.endMs - 2250 }
    }
}

private fun cosine(a: FloatArray, b: FloatArray): Double =
    if (a.size != b.size) -1.0 else a.indices.sumOf { (a[it] * b[it]).toDouble() }

/** Bounded in-memory exemplars per session. Only clean, disjoint observations can add exemplars. */
class LiteVoiceMemory(private val newBelow: Double = .48, private val matchMin: Double = .60,
    private val marginMin: Double = .10, private val updateMin: Double = .75) {
    private data class Voice(val vectors: MutableList<FloatArray>, var updatedUntil: Long)
    private val voices = linkedMapOf<String, Voice>()
    var id: String? = null
        private set

    var rejection: String? = null
        private set

    private fun reject(reason: String): String? { rejection = reason; return null }

    fun resolve(evidence: LiteWindow.Decision.Evidence, strict: (String) -> Boolean, create: () -> String): String? {
        rejection = null
        if (evidence.span.overlap) return reject("overlap")
        val vector = evidence.vector
        val clean = evidence.clean && evidence.speechMs >= 1300
        val scores = voices.map { (key, voice) -> key to voice.vectors.maxOf { cosine(it, vector) } }
            .sortedByDescending { it.second }
        val best = scores.firstOrNull()
        if (best != null && best.second >= newBelow) {
            val named = strict(best.first)
            val margin = best.second - (scores.getOrNull(1)?.second ?: -1.0)
            val voice = voices.getValue(best.first)
            if (best.second < matchMin) return reject("grey")
            if (margin < (if (named) .16 else marginMin)) return reject("margin")
            if (named && (!evidence.strict || cosine(voice.vectors.first(), vector) < .94)) return reject("named")
            if (!named && clean && evidence.span.startMs >= voice.updatedUntil && best.second >= updateMin && best.second < .96) {
                if (voice.vectors.size == 3) voice.vectors.removeAt(1).fill(0f)
                voice.vectors += vector.copyOf(); voice.updatedUntil = evidence.span.endMs
            }
            return best.first.also { id = it }
        }
        if (voices.size >= 32 || !clean) return reject("no_clean_seed")
        return create().also {
            voices[it] = Voice(mutableListOf(vector.copyOf()), evidence.span.endMs)
            id = it
        }
    }

    fun deactivate() { id = null }
    fun clear() { voices.values.forEach { it.vectors.forEach { v -> v.fill(0f) } }; voices.clear(); deactivate() }
}
