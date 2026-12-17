package org.localcaptions.devices.g2

import org.localcaptions.core.ExternalFrame
import org.localcaptions.core.SpeakerRole

/** Time-aligned hints; never used as identity evidence in conversation mode. */
internal class G2Features {
    private data class Sample(val start: Long, val end: Long, val direction: Int?, val role: SpeakerRole?)
    private val samples = ArrayDeque<Sample>()
    @Synchronized fun clear() = samples.clear()
    @Synchronized fun add(frame: ExternalFrame) {
        if (frame.gapBefore) samples.clear()
        samples.addLast(Sample(frame.startSample, frame.startSample + frame.pcm.size, frame.direction, frame.role))
        while (samples.isNotEmpty() && samples.first().end < frame.startSample - 30 * 16000) samples.removeFirst()
        while (samples.size > 600) samples.removeFirst()
    }
    @Synchronized fun direction(startMs: Long, endMs: Long): Int? {
        val first = startMs * 16; val last = endMs * 16
        val values = samples.filter { it.end > first && it.start < last }.mapNotNull { it.direction }.sorted()
        return values.takeIf { it.isNotEmpty() }?.get(values.size / 2)
    }
}
