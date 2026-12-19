package org.localcaptions.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin deterministic DSP channel augmentation for enrollment audio.
 * Synthesizes a far-field / glasses-like view (300-3400 Hz bandpass + light early reflections)
 * at enrollment time so contact profiles match both close-talk and distant/glasses microphones
 * with zero runtime inference cost.
 */
object EnrollmentAugment {
    fun farFieldGlasses(pcm: FloatArray, sampleRate: Int = 16_000): FloatArray {
        if (pcm.size < 160) return pcm.copyOf()
        val band = lowPass(highPass(pcm, 300.0, sampleRate), 3400.0, sampleRate)
        // Early room reflections (15 ms, 29 ms, 47 ms) at gentle decay.
        val d1 = (sampleRate * 0.015).toInt()
        val d2 = (sampleRate * 0.029).toInt()
        val d3 = (sampleRate * 0.047).toInt()
        val out = FloatArray(band.size)
        for (i in band.indices) {
            var v = band[i] * 0.78f
            if (i >= d1) v += band[i - d1] * 0.22f
            if (i >= d2) v += band[i - d2] * 0.14f
            if (i >= d3) v += band[i - d3] * 0.09f
            out[i] = v.coerceIn(-1f, 1f)
        }
        return matchRms(out, pcm)
    }

    private fun highPass(x: FloatArray, cutoffHz: Double, fs: Int): FloatArray {
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val dt = 1.0 / fs
        val a = (rc / (rc + dt)).toFloat()
        val y = FloatArray(x.size)
        var prevX = 0f
        var prevY = 0f
        for (i in x.indices) {
            val cur = a * (prevY + x[i] - prevX)
            y[i] = cur
            prevX = x[i]
            prevY = cur
        }
        return y
    }

    private fun lowPass(x: FloatArray, cutoffHz: Double, fs: Int): FloatArray {
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val dt = 1.0 / fs
        val a = (dt / (rc + dt)).toFloat()
        val y = FloatArray(x.size)
        var prevY = x[0]
        y[0] = prevY
        for (i in 1 until x.size) {
            prevY += a * (x[i] - prevY)
            y[i] = prevY
        }
        return y
    }

    private fun matchRms(target: FloatArray, reference: FloatArray): FloatArray {
        val rRef = sqrt(reference.sumOf { (it * it).toDouble() } / reference.size)
        val rTgt = sqrt(target.sumOf { (it * it).toDouble() } / target.size)
        if (rTgt < 1e-6 || rRef < 1e-6) return target
        val gain = (rRef / rTgt).toFloat()
        for (i in target.indices) target[i] = (target[i] * gain).coerceIn(-1f, 1f)
        return target
    }
}
