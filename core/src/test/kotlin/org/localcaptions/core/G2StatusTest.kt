package org.localcaptions.core

import org.junit.Assert.assertEquals
import org.junit.Test

class G2StatusTest {
    @Test fun bluetoothTakesPriority() {
        assertEquals(G2Status.OFF, g2Status(false, false, 0))
        assertEquals(G2Status.MISSING, g2Status(true, false, 0))
    }

    @Test fun bridgeStillWorksWithoutPermission() {
        for (found in listOf(true, null)) {
            assertEquals(G2Status.WAITING, g2Status(true, found, null))
            assertEquals(G2Status.SILENT, g2Status(true, found, Long.MAX_VALUE))
            assertEquals(G2Status.AUDIO, g2Status(true, found, 2_000))
            assertEquals(G2Status.SILENT, g2Status(true, found, 2_001))
        }
    }
}
