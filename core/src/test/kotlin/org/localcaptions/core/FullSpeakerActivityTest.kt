package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class FullSpeakerActivityTest {
    @Test fun splitsRunsAtOverlapAndKeepsEpochAndOrigin() {
        val logits = FloatArray(32) { -1f }.apply {
            this[0] = 2f; this[8] = 1f; this[9] = 2f; this[16] = 2f
            this[24] = 0f
        }
        val activities = fullSpeakerActivity("s", 2, 720, 4, logits)
        assertEquals(listOf("s:full:2:1", "s:full:2:1", "s:full:2:2", "s:full:2:1"), activities.map { it.sessionSpeakerId })
        assertEquals(listOf(720L, 730L, 730L, 740L), activities.map { it.startMs })
        assertEquals(listOf(730L, 740L, 740L, 750L), activities.map { it.endMs })
        assertEquals(listOf(false, true, true, false), activities.map { it.overlap })
        assertEquals(.7310586f, activities[1].score!!, .000001f)
    }
}
