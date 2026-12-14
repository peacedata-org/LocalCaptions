package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class FullRealtimeBudgetTest {
    @Test fun burstRecoversButSustainedLagFails() {
        val b = FullRealtimeBudget()
        for (ms in 0L..5_000L step 100) {
            val lag = if (ms in 1_000..3_000 || ms >= 4_000) 1_000 else 100
            assertFalse(b.overloaded(ms, (ms - lag).coerceAtLeast(0), 0))
            assertEquals(ms >= 3_000, b.checked)
        }
        assertFalse(b.overloaded(6_900, 6_000, 0))
        assertTrue(b.overloaded(7_000, 6_100, 0))
        b.reset()
        assertFalse(b.checked)
        assertFalse(b.overloaded(10_000, 9_000, 0))
        assertFalse(b.overloaded(13_000, 13_000, 0))
        assertTrue(b.checked)
    }

    @Test fun droppedAudioFailsOnceChecked() {
        val b = FullRealtimeBudget()
        assertFalse(b.overloaded(0, 0, 1))      // warm-up drop before the first check is tolerated
        assertFalse(b.overloaded(3_000, 3_000, 1))
        assertFalse(b.overloaded(3_100, 3_100, 1))
        assertTrue(b.overloaded(3_200, 3_200, 2))
    }
}
