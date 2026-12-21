package org.localcaptions.devices.g2

import org.localcaptions.core.AudioChunk
import org.localcaptions.core.ExternalFrame

/** Stitch independent 16 kHz counters without removing lost time within a stream. */
internal class G2AudioTimeline {
    private var lastWasPhone: Boolean? = null
    private var sourceEnd = 0L
    private var endSample = 0L
    private var newConnection = false

    @Synchronized fun reset() {
        lastWasPhone = null
        sourceEnd = 0L
        endSample = 0L
        newConnection = false
    }

    @Synchronized fun reconnect() {
        newConnection = true
    }

    @Synchronized fun glasses(frame: ExternalFrame): ExternalFrame {
        val result = append(frame, phone = false, forceGap = newConnection)
        newConnection = false
        return result
    }

    @Synchronized fun phone(chunk: AudioChunk): ExternalFrame {
        require(chunk.sampleRate == 16000)
        val pcm = ShortArray(chunk.pcm.size) {
            (chunk.pcm[it] * 32768).toInt().coerceIn(-32768, 32767).toShort()
        }
        return append(ExternalFrame(chunk.startSample, pcm, null, null), phone = true)
    }

    private fun append(frame: ExternalFrame, phone: Boolean, forceGap: Boolean = false): ExternalFrame {
        val restart = forceGap || (lastWasPhone != null && lastWasPhone != phone) || frame.startSample < sourceEnd
        val skipped = if (restart) 0L else frame.startSample - sourceEnd
        val start = endSample + skipped
        val gap = frame.gapBefore || restart || (lastWasPhone != null && skipped > 0)
        sourceEnd = frame.startSample + frame.pcm.size
        endSample = start + frame.pcm.size
        lastWasPhone = phone
        return frame.copy(startSample = start, gapBefore = gap)
    }
}
