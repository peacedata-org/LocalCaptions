package org.localcaptions.core

/** Compare combined compute to the PCM clock, not wall time or session-wide averages. */
class FullRealtimeBudget {
    private var startSamples: Long? = null
    private var startComputeNs = 0L

    fun reset() { startSamples = null }

    fun overloaded(samples: Long, computeNs: Long): Boolean {
        val origin = startSamples
        if (origin == null) {
            startSamples = samples
            startComputeNs = computeNs
            return false
        }
        val elapsed = samples - origin
        if (elapsed < 48_000) return false
        val overloaded = computeNs - startComputeNs > elapsed * 62_500.0 * 0.95
        startSamples = samples
        startComputeNs = computeNs
        return overloaded
    }
}
