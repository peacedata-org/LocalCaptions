package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class FullRealtimeBudgetTest {
    @Test fun burstRecoversButSustainedLagFails() {
        val b = FullRealtimeBudget()
        for (ms in 0L..5_000L step 100) {
            val lag = if (ms in 1_000..3_000 || ms >= 4_000) 1_000 else 100
            assertFalse(b.overloaded(ms, (ms - lag).coerceAtLeast(0)))
            assertEquals(ms >= 3_000, b.checked)
        }
        assertFalse(b.overloaded(6_900, 6_000))
        assertTrue(b.overloaded(7_000, 6_100))
        b.reset()
        assertFalse(b.checked)
        assertFalse(b.overloaded(10_000, 9_000))
        assertFalse(b.overloaded(13_000, 13_000))
        assertTrue(b.checked)
    }
}
