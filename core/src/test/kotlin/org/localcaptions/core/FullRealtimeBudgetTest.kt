package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class FullRealtimeBudgetTest {
    @Test fun sustainedOverloadTriggersOnlyAfterThreeSeconds() {
        val budget = FullRealtimeBudget()
        assertFalse(budget.overloaded(1600, 100_000_000))
        assertFalse(budget.overloaded(32_000, 2_000_000_000))
        assertTrue(budget.overloaded(49_600, 3_200_000_000))
    }

    @Test fun healthyWindowsAndModeResetDoNotTriggerFallback() {
        val budget = FullRealtimeBudget()
        assertFalse(budget.overloaded(0, 0))
        assertFalse(budget.overloaded(48_000, 2_400_000_000))
        budget.reset()
        assertFalse(budget.overloaded(96_000, 9_000_000_000))
        assertFalse(budget.overloaded(144_000, 11_400_000_000))
    }
}
