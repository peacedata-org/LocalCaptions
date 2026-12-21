package org.localcaptions.core

import kotlin.math.abs

/** Detects a sustained pure tone, not its source. Feed sequential mono 16 kHz PCM. */
class SignalDetector {
    private var session: String? = null
    private var nextSample = 0L
    private var count = 0
    private var previous = 0.0
    private var older = 0.0
    private var energy = 0.0
    private var pairEnergy = 0.0
    private var product = 0.0
    private var anchor = 0.0
    private var frames = 0
    private var cooldown = 0

    fun reset() {
        session = null
        clearFrame()
        frames = 0
        cooldown = 0
    }

    fun accept(chunk: AudioChunk): Boolean {
        if (chunk.sampleRate != 16_000) {
            reset()
            return false
        }
        if (chunk.sessionId != session || chunk.startSample != nextSample) reset()
        session = chunk.sessionId
        nextSample = chunk.startSample + chunk.pcm.size
        var detected = false
        for (sample in chunk.pcm) {
            // A sinusoid obeys x[n] + x[n-2] = 2 cos(ω) x[n-1]. Fit this
            // relation over 20 ms with scalar sums and two delay registers.
            val x = sample.toDouble()
            if (count >= 2) {
                val pair = older + x
                energy += previous * previous
                pairEnergy += pair * pair
                product += previous * pair
            }
            older = previous
            previous = x
            if (++count == 320) {
                if (finishFrame()) detected = true
                clearFrame()
            }
        }
        return detected
    }

    private fun finishFrame(): Boolean {
        if (cooldown > 0) cooldown--
        val coefficient = product / energy
        // RMS >= 0.01, roughly 800–4000 Hz, little broadband residual.
        if (!(energy >= 318 * 0.0001 && coefficient in -0.01..1.903 &&
                pairEnergy - coefficient * product < 0.025 * energy)) {
            frames = 0
            return false
        }
        if (frames == 0 || abs(anchor - coefficient) > 0.012) {
            anchor = coefficient
            frames = 0
        }
        // Fire once at 100 ms; a continuous tone stays latched past the refractory period.
        if (++frames != 5 || cooldown > 0) return false
        cooldown = 75
        return true
    }

    private fun clearFrame() {
        count = 0
        previous = 0.0
        older = 0.0
        energy = 0.0
        pairEnergy = 0.0
        product = 0.0
    }
}
