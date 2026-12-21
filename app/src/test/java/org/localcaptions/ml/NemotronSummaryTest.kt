package org.localcaptions.ml

import org.junit.Assert.assertEquals
import org.junit.Test
import org.localcaptions.ml.nemotron.Step

class NemotronSummaryTest {
    @Test fun distinguishesGpuFromHtpFallbackBeforeFirstStep() {
        assertEquals("A=GPU B=GPU", nemotronSummary(false, false, null))
        assertEquals("A=GPU B=HTP", nemotronSummary(true, true, null))
        assertEquals("A=GPU B=GPU(HTP fallback)", nemotronSummary(true, false, null))
    }

    @Test fun reportsOnlyBackendAndGraphAndTotalTimesAfterFallback() {
        val step = Step(123, 456, 8, 0, 1, intArrayOf(), intArrayOf(), floatArrayOf(99f), 1,
            melMs = 1.0, frontendMs = 0.25, encoderMs = 4.5, cacheMs = 2.0, totalMs = 7.75)
        assertEquals("A=GPU B=GPU(HTP fallback) A/B/step=0.25/4.50/7.75ms",
            nemotronSummary(true, false, step))
    }
}
