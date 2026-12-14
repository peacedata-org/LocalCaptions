package org.localcaptions.core

/** A short inference burst is fine. Fall back only if a worker stays behind the PCM clock. */
class FullRealtimeBudget {
    private var startMs: Long? = null
    private var behindSinceMs: Long? = null
    var checked = false
        private set

    fun reset() { startMs = null; behindSinceMs = null; checked = false }

    fun overloaded(capturedMs: Long, processedMs: Long): Boolean {
        if (startMs == null) startMs = capturedMs
        if (capturedMs - startMs!! >= 3_000) checked = true
        // 800 ms tolerates one 720 ms Nemotron step but leaves headroom in the 12 × 100 ms queues.
        if (capturedMs - processedMs < 800) behindSinceMs = null
        else if (behindSinceMs == null) behindSinceMs = capturedMs
        return behindSinceMs?.let { capturedMs - it >= 3_000 } ?: false
    }
}
