package org.localcaptions.core

import kotlin.math.sqrt

/** Thresholds in hundredths. A nonzero top selects symmetric impostor normalization. */
class CaptionScoring(val cutoff: Int = 84, val shortPenalty: Int = 0, val top: Int = 0,
    private val cohort: List<FloatArray> = emptyList(), val edge: Int = 0, val edgeMs: Long = 1000,
    val switchCost: Int = 0, val matchFloor: Float = .60f) {
    companion object {
        // VoxForge v2: corroborate both edges before naming a caption.
        val production = CaptionScoring(cutoff = 72, edge = 60, edgeMs = 1200)
    }

    init { require(switchCost in 0..6); require(top == 0 || top in 2..cohort.size) }

    internal fun threshold(ms: Long) = cutoff / 100f + if (ms < 2500) shortPenalty / 100f else 0f

    // Keep the winning raw profile and margin. Only the absolute acceptance score changes.
    internal fun score(vector: FloatArray, match: ContactMatch, profiles: List<VoiceProfile>): Float {
        if (top == 0) return match.cosineSimilarity
        val query = normalizeEmbedding(vector)
        val ref = profiles.asSequence().filter { it.contactId == match.contactId && it.quality.usable &&
            it.modelId == "campplus" && it.modelVersion == "zh-en-16k-advanced-2023" }
            .map { it.embedding }.filter { it.size == query.size }.maxBy { cosine(query, it) }
        fun z(x: FloatArray): Double {
            val scores = cohort.map { cosine(x, it) }.sortedDescending().take(top)
            val mean = scores.average()
            val sd = sqrt(scores.sumOf { (it - mean) * (it - mean) } / top)
            return if (sd < 1e-6) Double.NEGATIVE_INFINITY else (match.cosineSimilarity - mean) / sd
        }
        // Affine scale: .04 per standard deviation, preserving the existing half/track offsets.
        return (.60 + .02 * (z(query) + z(ref))).toFloat()
    }
}
