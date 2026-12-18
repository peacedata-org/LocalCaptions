package org.localcaptions.devices.g2

import kotlin.math.roundToInt
import org.localcaptions.core.ExternalFrame
import org.localcaptions.core.SpeakerRole

/** Time-aligned hints; never used as identity evidence in conversation mode. */
internal class G2Features {
    private data class Sample(val start: Long, val end: Long, val direction: Int?, val role: SpeakerRole?, val weight: Double, val audible: Boolean, var speech: Float = 0f)
    private val samples = ArrayDeque<Sample>()
    @Synchronized fun clear() = samples.clear()
    @Synchronized fun add(frame: ExternalFrame) {
        if (frame.gapBefore) samples.clear()
        val gate = .003 * 32768 * if (frame.walking) 1.585 else 1.0
        samples.addLast(Sample(frame.startSample, frame.startSample + frame.pcm.size, frame.direction, frame.role, frame.directionWeight,
            frame.pcm.sumOf { it.toDouble() * it } >= frame.pcm.size * gate * gate))
        while (samples.isNotEmpty() && samples.first().end < frame.startSample - 30 * 16000) samples.removeFirst()
        while (samples.size > 600) samples.removeFirst()
    }
    @Synchronized fun vad(end: Long, speech: Float) {
        samples.filter { it.start >= end - 8000 && it.end <= end }.forEach { it.speech = speech }
    }
    // The caller must also have a confident owner match. Role alone never admits speech.
    @Synchronized fun voiced(startMs: Long, endMs: Long): Boolean {
        val span = samples.filter { it.end > startMs * 16 && it.start < endMs * 16 && it.audible }
        val threshold = if (span.any { it.role == SpeakerRole.SELF }) .25 else .4
        return span.isNotEmpty() && span.map { it.speech }.average() >= threshold
    }
    @Synchronized fun direction(startMs: Long, endMs: Long): Int? {
        val first = startMs * 16; val last = endMs * 16
        val span = samples.filter { it.end > first && it.start < last }
        val values = span.filter { it.direction != null }
        val weight = values.sumOf { it.weight }
        if (weight == 0.0 || weight < .3 * span.size) return null
        val mean = values.sumOf { it.weight * it.direction!! } / weight
        val variance = values.sumOf { val delta = it.direction!! - mean; it.weight * delta * delta } / weight
        return mean.roundToInt().takeIf { variance <= 25 * 25 }
    }
}
