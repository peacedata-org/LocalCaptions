package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    @Test fun onlyNewStableTags() {
        assertEquals("1.10.0", newerStableVersion("v1.10.0", "1.9.9"))
        for (tag in listOf("v1.9.9", "v1.9.8", "v0.99.99", "v2.0.0-beta", "v2.00.0", "2.0.0", "v2.0.0/x"))
            assertNull(newerStableVersion(tag, "1.9.9"))
    }

    @Test fun throttleAttemptsEvenAfterFailureOrClockRollback() {
        assertFalse(automaticCheckDue(false, true, null, 0))
        assertFalse(automaticCheckDue(true, false, null, 0))
        assertTrue(automaticCheckDue(true, true, null, 0))
        assertFalse(automaticCheckDue(true, true, 10, 0))
        assertFalse(automaticCheckDue(true, true, 10, 86_400_009))
        assertTrue(automaticCheckDue(true, true, 10, 86_400_010))
    }
}
