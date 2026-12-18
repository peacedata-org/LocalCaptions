package org.localcaptions.devices.g2

import org.localcaptions.core.ExternalFrame
import org.localcaptions.core.SpeakerRole

/** Time-aligned hints; never used as identity evidence in conversation mode. */
internal class G2Features {
    private data class Sample(val start: Long, val end: Long, val direction: Int?, val role: SpeakerRole?, val audible: Boolean, var speech: Float = 0f)
    private val samples = ArrayDeque<Sample>()
    @Synchronized fun clear() = samples.clear()
    @Synchronized fun add(frame: ExternalFrame) {
        if (frame.gapBefore) samples.clear()
        samples.addLast(Sample(frame.startSample, frame.startSample + frame.pcm.size, frame.direction, frame.role,
            frame.pcm.sumOf { it.toDouble() * it } >= frame.pcm.size * (.003 * 32768) * (.003 * 32768)))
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
        val values = samples.filter { it.end > first && it.start < last }.mapNotNull { it.direction }.sorted()
        return values.takeIf { it.isNotEmpty() }?.get(values.size / 2)
    }
}
