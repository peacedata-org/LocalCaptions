package org.localcaptions.core

import kotlin.math.*
import kotlin.random.Random

private fun rms(x: FloatArray) = if (x.isEmpty()) 0.0 else sqrt(x.sumOf { it.toDouble()*it } / x.size)
/** Display only: -60 dBFS (silence) to -12 dBFS (full bar), independent of embedding gain. */
fun enrollmentLevel(x: FloatArray) = ((20*log10(rms(x).coerceAtLeast(.001)) + 60)/48).toFloat().coerceIn(0f,1f)
fun normalizeTake(x: FloatArray) {
    val peak = x.maxOfOrNull { abs(it) } ?: return
    if (peak == 0f) return
    val gain = minOf(16.0, .12 / rms(x), .94 / peak).toFloat()
    for (i in x.indices) x[i] *= gain
}

enum class AcousticView { NOISE_12, NOISE_22, ROOM, QUIET, SLOW, FAST, DISTANT }

/** Synthetic conditions for 16 kHz mono. Input is already quality-checked and normalized. */
fun acousticCopy(x: FloatArray, view: AcousticView, seed: Int): FloatArray {
    when (view) {
        AcousticView.NOISE_12, AcousticView.NOISE_22 -> {
            // Voss–McCartney pink noise: sample-and-hold sources at octave-spaced rates.
            val random = Random(seed); val octaves = FloatArray(10) { random.nextFloat() - .5f }
            var sum = octaves.sum()
            val noise = FloatArray(x.size) { i ->
                val k = Integer.numberOfTrailingZeros(i+1)
                if (k < octaves.size) { sum -= octaves[k]; octaves[k] = random.nextFloat() - .5f; sum += octaves[k] }
                sum + random.nextFloat() - .5f
            }
            val gain = (rms(x) / (rms(noise).coerceAtLeast(1e-8) * 10.0.pow(if (view == AcousticView.NOISE_12) .6 else 1.1))).toFloat()
            for (i in x.indices) noise[i] = (x[i] + gain * noise[i]).coerceIn(-1f, 1f)
            return noise
        }
        AcousticView.ROOM -> return FloatArray(x.size) { i -> (.68f*x[i] + .20f*(x.getOrNull(i-369) ?: 0f) + .12f*(x.getOrNull(i-837) ?: 0f)) }
        AcousticView.QUIET -> return FloatArray(x.size) { x[it] * .38f }
        AcousticView.DISTANT -> { var y = 0f; return FloatArray(x.size) { y += .42f * (x[it]-y); .6f*y } }
        AcousticView.SLOW, AcousticView.FAST -> {
            val rate = if (view == AcousticView.FAST) 1.05 else .95
            return FloatArray((x.size / rate).toInt()) { i -> val pos = i * rate; val j = pos.toInt()
                x[j] + ((x.getOrNull(j+1) ?: x[j]) - x[j]) * (pos-j).toFloat() }
        }
    }
}

/** Always keep the clean centroid. Each extra view pools two different accepted phrases; outlier
 * takes are never augmented. The longest take also gives a view through the glasses' microphones. Synthetic copies don't count toward the 20 seconds of real speech. */
fun enrollmentViews(profiles: List<VoiceProfile>, takes: List<FloatArray>, accepted: List<Int>, extract: (FloatArray) -> FloatArray): List<VoiceProfile> {
    require(accepted.sumOf { profiles[it].quality.cleanSpeechMs } >= 20_000 && accepted.size >= 2)
    fun embedded(i: Int, pcm: FloatArray): VoiceProfile = try {
        val v = extract(pcm); val p = profiles[i]
        try { VoiceProfile(contactId=p.contactId, modelId=p.modelId, modelVersion=p.modelVersion, embedding=v, quality=p.quality) }
        finally { v.fill(0f) }
    } finally { pcm.fill(0f) }
    return buildList {
        add(averageTake(accepted.map(profiles::get)))
        for (view in AcousticView.entries) add(averageTake(listOf(view.ordinal, view.ordinal + accepted.size/2).map { offset ->
            val i = accepted[offset % accepted.size]
            embedded(i, acousticCopy(takes[i], view, i))
        }))
        val longest = accepted.maxBy { takes[it].size }
        if (takes[longest].size >= 24_000) add(embedded(longest, EnrollmentAugment.farFieldGlasses(takes[longest])))
    }
}
