package org.localcaptions.core

/** Experiment defaults, deliberately not a calibrated probability or universal voice threshold. */
data class MatchThresholds(
    val ordinarySimilarity: Float = .60f,
    val ordinaryMargin: Float = .12f,
    val ordinaryObservations: Int = 2,
    val minimumSpeechMs: Long = 1500,
    val minimumObservationSeparationMs: Long = 500,
    val maximumGapMs: Long = 4000,
) {
    init {
        require(ordinarySimilarity in -1f..1f)
        require(ordinaryMargin in 0f..2f)
        require(ordinaryObservations > 0)
        require(minimumSpeechMs > 0 && minimumObservationSeparationMs > 0 && maximumGapMs > 0)
    }

    companion object {
        fun forModel(modelId: String): MatchThresholds =
            if (modelId == NameTracking.REDIMNET_MODEL) MatchThresholds(ordinarySimilarity = 0.50f)
            else MatchThresholds()
    }
}

data class ContactMatch(val contactId: String, val cosineSimilarity: Float, val margin: Float, val stable: Boolean,
    val acceptanceScore: Float = cosineSimilarity)

class MatchDecision(val outcome: String, val bestId: String?, val score: Float?, val runnerUp: Float?, val threshold: Float, val speechMs: Long)

/** One matcher per session speaker. Uncertain observations reset stability and never hide speech. */
class ContactMatcher(private val thresholds: MatchThresholds = MatchThresholds()) {
    private var candidate: String? = null
    private var count = 0
    private var lastTime: Long? = null

    @Synchronized fun reset() { candidate = null; count = 0; lastTime = null }

    @Synchronized fun identify(
        embedding: FloatArray,
        modelId: String,
        modelVersion: String,
        contacts: List<Contact>,
        profiles: List<VoiceProfile>,
        cleanSpeechMs: Long,
        observationMs: Long,
        overlap: Boolean = false,
        automaticRecognition: Boolean = true,
        trace: ((MatchDecision) -> Unit)? = null,
    ): ContactMatch? {
        fun unavailable(reason: String): ContactMatch? {
            trace?.invoke(MatchDecision(reason, null, null, null, thresholds.ordinarySimilarity, cleanSpeechMs))
            reset(); return null
        }
        if (overlap || cleanSpeechMs < thresholds.minimumSpeechMs) return unavailable("insufficient")
        val query = runCatching { normalizeEmbedding(embedding) }.getOrNull() ?: return unavailable("invalid")
        if (!automaticRecognition) return unavailable("disabled")
        val ids = contacts.mapTo(hashSetOf()) { it.id }
        val scores = profiles.asSequence().filter {
            it.quality.usable && it.modelId == modelId && it.modelVersion == modelVersion &&
                it.contactId in ids
        }.mapNotNull { profile ->
            val stored = profile.embedding
            if (stored.size != query.size) null
            else profile.contactId to query.indices.sumOf { (query[it] * stored[it]).toDouble() }.toFloat().coerceIn(-1f, 1f)
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }.entries.sortedByDescending { it.value }
        val best = scores.firstOrNull() ?: return unavailable("no-profile")
        val continuing = candidate == best.key && count >= thresholds.ordinaryObservations &&
            lastTime?.let { observationMs - it in 0..thresholds.maximumGapMs } == true
        val similarity = thresholds.ordinarySimilarity - if (continuing) .05f else 0f
        val margin = best.value - (scores.getOrNull(1)?.value ?: -1f)
        fun report(reason: String) { trace?.invoke(MatchDecision(reason, best.key, best.value, scores.getOrNull(1)?.value, similarity, cleanSpeechMs)) }
        if (best.value < similarity || margin < thresholds.ordinaryMargin) { report("reject"); reset(); return null }
        val previousTime = lastTime
        if (best.key != candidate || previousTime == null || observationMs < previousTime ||
            observationMs - previousTime > thresholds.maximumGapMs) {
            candidate = best.key; count = 1; lastTime = observationMs
        } else if (observationMs - previousTime >= thresholds.minimumObservationSeparationMs) {
            count++; lastTime = observationMs
        }
        val stable = count >= thresholds.ordinaryObservations
        report(if (continuing) "hold" else if (stable) "confirm" else "candidate")
        return ContactMatch(best.key, best.value, margin, stable)
    }
}
