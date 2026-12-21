package org.localcaptions.devices.g2

import org.junit.Assert.*
import org.junit.Test

class G2RecoveryTest {
    @Test fun onlyLostLiveAudioTriggersThePhoneOnce() {
        val route = G2Recovery()
        assertFalse(route.takeOver(null, true, false))
        route.frame()
        assertFalse(route.takeOver(0, true, false))
        assertFalse(route.takeOver(1199, true, false))
        assertTrue(route.takeOver(1200, true, false))
        assertFalse(route.takeOver(null, true, false))
        route.frame()
        assertFalse(route.phone)
        assertTrue(route.takeOver(null, true, false))
    }

    @Test fun neverOpenOnPauseStopOrPrivateSample() {
        val route = G2Recovery()
        route.frame()
        assertFalse(route.takeOver(null, false, false))
        assertFalse(route.takeOver(null, true, true))
        route.suspendCapture()
        assertFalse(route.takeOver(Long.MAX_VALUE, true, false))
    }
}
