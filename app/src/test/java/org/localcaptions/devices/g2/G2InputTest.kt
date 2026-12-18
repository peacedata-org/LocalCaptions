package org.localcaptions.devices.g2

import org.junit.Assert.*
import org.junit.Test
import org.localcaptions.core.*

class G2InputTest {
    private val frames = mutableListOf<ExternalFrame>()
    private val input = G2Input { frames.add(it) }
    private fun feed(i: Int, gap: Boolean = false) = input.accept(ExternalFrame(i * 800L,
        ShortArray(800) { Short.MIN_VALUE }, null, SpeakerRole.SELF, gapBefore = gap))

    @Test fun pausedConversationAllowsPrivateVoiceSampleWithoutResuming() {
        feed(0); input.pause(true); feed(1)
        val ring = PcmRingBuffer()
        input.sample(ring::append); feed(2); feed(3); input.sample(null); feed(4)
        assertEquals(100L, ring.durationMs)
        assertEquals(-1f, ring.snapshot()!!.pcm.first(), 0f)
        assertEquals(1, frames.size)
        input.pause(false); feed(5); feed(6)
        assertEquals(listOf(0L, 4000L, 4800L), frames.map { it.startSample })
        assertEquals(listOf(false, true, false), frames.map { it.gapBefore })
    }

    @Test fun cancelErasesTemporaryPcmAndRestartsConversationAtGap() {
        var borrowed: FloatArray? = null
        input.sample { borrowed = it.pcm }
        feed(1); input.sample(null); feed(2)
        assertTrue(borrowed!!.all { it == 0f })
        assertTrue(frames.single().gapBefore)
    }

    @Test fun transportGapEvenWithAdjacentTimestampsCannotSpliceProbe() {
        val ring = PcmRingBuffer()
        input.sample(ring::append); feed(0); feed(1, gap = true)
        assertEquals(50L, ring.durationMs)
    }
}
