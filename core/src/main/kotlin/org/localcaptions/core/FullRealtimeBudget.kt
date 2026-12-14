package org.localcaptions.core

/** A short inference burst is fine. Fall back if a worker stays behind the PCM clock or audio gets dropped. */
class FullRealtimeBudget {
    private var startMs: Long? = null
    private var behindSinceMs: Long? = null
    private var lastDropped = -1
    var checked = false
        private set

    fun reset() { startMs = null; behindSinceMs = null; lastDropped = -1; checked = false }

    /** [dropped]: total audio blocks lost so far. Dropped blocks advance [processedMs] without hiding the loss. */
    fun overloaded(capturedMs: Long, processedMs: Long, dropped: Int): Boolean {
        if (startMs == null) startMs = capturedMs
        if (capturedMs - startMs!! >= 3_000) checked = true
        val newDrops = lastDropped in 0 until dropped && checked
        lastDropped = dropped
        if (newDrops) return true
        // 800 ms tolerates one 720 ms Nemotron step but leaves headroom in the 12 × 100 ms queues.
        if (capturedMs - processedMs < 800) behindSinceMs = null
        else if (behindSinceMs == null) behindSinceMs = capturedMs
        return behindSinceMs?.let { capturedMs - it >= 3_000 } ?: false
    }
}
