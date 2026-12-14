package org.localcaptions.core

import kotlin.math.sqrt

/** Session-only descriptive hints, not biometric identity or demographic classification. */
class VoiceTraits {
    private class Evidence {
        val pitch = IntArray(401)
        var voiced = 0
        var rough = 0
        var speechMs = 0L
        var syllables = 0L
        var textMs = 0L
        var textEndMs = 0L
        var endMs = 0L
        var label: String? = null
    }
    private val voices = mutableMapOf<String, Evidence>()
    private val labels = mutableMapOf<String, Int>()

    @Synchronized fun label(id: String): String? = voices[id]?.let { evidence ->
        evidence.label?.let { it + speed(evidence) }
    }

    private fun speed(evidence: Evidence): String {
        if (evidence.textMs < 3000) return ""
        val rate = evidence.syllables * 1000.0 / evidence.textMs
        return when {
            rate >= 6.5 -> ", быстрая речь"
            rate <= 2.0 && evidence.syllables >= 6 -> ", медленная речь"
            else -> ""
        }
    }
    @Synchronized fun evidenceStart(id: String, startMs: Long): Long? {
        val evidence = voices[id] ?: return startMs
        return if (evidence.label == null) maxOf(startMs, evidence.endMs) else null
    }

    @Synchronized fun observeText(id: String, startMs: Long, endMs: Long, text: String) {
        val evidence = voices.getOrPut(id) { Evidence() }
        if (evidence.textMs >= 3000 || startMs < evidence.textEndMs || endMs <= startMs || text.isBlank()) return
        evidence.textEndMs = endMs
        evidence.textMs += endMs - startMs
        evidence.syllables += text.count { it.lowercaseChar() in "аеёиоуыэюя" }
    }

    /** Single-speaker PCM evidence; repeated/overlapping intervals are ignored. */
    @Synchronized fun observe(id: String, startMs: Long, endMs: Long, pcm: FloatArray, text: String) {
        val evidence = voices.getOrPut(id) { Evidence() }
        if (evidence.label != null || startMs < evidence.endMs || endMs <= startMs ||
            pcm.size.toLong() != (endMs - startMs) * 16) return
        evidence.endMs = endMs
        evidence.speechMs += endMs - startMs
        observeText(id, startMs, endMs, text)
        // 50 ms non-overlapping frames; average groups of four samples for cheap 4 kHz correlation.
        val frame = DoubleArray(200)
        for (offset in 0..pcm.size - 800 step 800) {
            for (i in frame.indices) {
                val j = offset + i * 4
                frame[i] = (pcm[j] + pcm[j + 1] + pcm[j + 2] + pcm[j + 3]) / 4.0
            }
            val mean = frame.average()
            for (i in frame.indices) frame[i] -= mean
            if (frame.sumOf { it * it } / frame.size < .000064) continue
            val peaks = DoubleArray(69)
            for (lag in 9..68) {
                var xy = 0.0; var xx = 0.0; var yy = 0.0
                for (i in 0 until frame.size - lag) {
                    val a = frame[i]; val b = frame[i + lag]
                    xy += a * b; xx += a * a; yy += b * b
                }
                peaks[lag] = if (xx * yy > 0) xy / sqrt(xx * yy) else 0.0
            }
            val candidates = (10..67).filter { peaks[it] >= peaks[it - 1] && peaks[it] > peaks[it + 1] }
            val best = candidates.maxOfOrNull { peaks[it] } ?: continue
            if (best < .65) continue
            val lag = candidates.first { peaks[it] >= maxOf(.65, best * .90) }
            val hz = (4000.0 / lag).toInt().coerceIn(60, 400)
            evidence.pitch[hz]++
            evidence.voiced++
            if (peaks[lag] < .78) evidence.rough++
        }
        // At least 3 s of activity, including 1.2 s of periodic (voiced) frames.
        if (evidence.speechMs < 3000 || evidence.voiced < 24) return
        var count = 0
        val median = evidence.pitch.indices.first { count += evidence.pitch[it]; count * 2 >= evidence.voiced }
        // Pitch alone cannot establish gender or age confidently.
        val band = when {
            median < 150 -> "низкий"
            median > 240 -> "высокий"
            else -> "средний"
        }
        val rough = if (evidence.rough * 4 >= evidence.voiced * 3) ", хриплый" else ""
        val description = ("$band голос" + rough).replaceFirstChar { it.uppercaseChar() }
        val number = (labels[description] ?: 0) + 1
        labels[description] = number
        // Latch pitch/roughness; speech rate can arrive later with finalized text.
        evidence.label = if (number == 1) description else "$description $number"
    }
}
