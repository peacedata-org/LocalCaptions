package org.localcaptions.devices.g2

import org.junit.Assert.*
import org.junit.Test
import org.localcaptions.core.*

class G2AudioTimelineTest {
    private val timeline = G2AudioTimeline()
    private fun frame(start: Long) = ExternalFrame(start, ShortArray(4), 35, SpeakerRole.OTHER,
        directionWeight = 0.6, walking = true)
    private fun phone(start: Long) = timeline.phone(AudioChunk("test", start, 16000,
        floatArrayOf(-2f, -.5f, 0f, .5f, 1f)))

    @Test fun switchesStitchCountersAndKeepSourceMetadataSeparate() {
        timeline.glasses(frame(0))
        val mic = phone(500)
        assertEquals(4L, mic.startSample)
        assertTrue(mic.gapBefore)
        assertNull(mic.role)
        assertNull(mic.direction)
        assertArrayEquals(shortArrayOf(-32768, -16384, 0, 16384, 32767), mic.pcm)
        val next = frame(900)
        assertEquals(next.copy(startSample = 9, gapBefore = true), timeline.glasses(next))
        assertFalse(timeline.glasses(frame(904)).gapBefore)
    }

    @Test fun preservesMissingSamplesAfterRebaseAndMarksCounterRestart() {
        timeline.glasses(frame(0))
        val frames = listOf(phone(500), phone(513), phone(0), phone(5))
        assertEquals(listOf(4L, 17L, 22L, 27L), frames.map { it.startSample })
        assertEquals(listOf(true, true, true, false), frames.map { it.gapBefore })
    }

    @Test fun reconnectForcesOneBreakAndResetClearsPendingBreak() {
        timeline.glasses(frame(0))
        timeline.reconnect()
        val next = frame(100)
        assertEquals(next.copy(startSample = 4, gapBefore = true), timeline.glasses(next))
        assertFalse(timeline.glasses(frame(104)).gapBefore)
        assertTrue(timeline.glasses(frame(108).copy(gapBefore = true)).gapBefore)
        timeline.reconnect()
        timeline.reset()
        val first = frame(0)
        assertEquals(first, timeline.glasses(first))
    }
}
