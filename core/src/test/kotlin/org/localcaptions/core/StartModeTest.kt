package org.localcaptions.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StartModeTest {
    @Test fun automaticRequiresHealthyFullOnSameModelSetAndNoFallback() {
        val defaults = AppPreferences()
        assertEquals(SpeakerMode.LITE, defaults.startMode("a", true))
        val healthy = defaults.copy(fullRealtimeResults = setOf("+a"))
        assertEquals(SpeakerMode.FULL, healthy.startMode("a", true))
        assertEquals(SpeakerMode.LITE, healthy.startMode("a", false))
        assertEquals(SpeakerMode.LITE, healthy.startMode("b", true))
        val fallback = healthy.copy(fullRealtimeResults = setOf("+a", "-a"))
        assertEquals(SpeakerMode.LITE, fallback.startMode("a", true))
    }

    @Test fun disabledPreservesManualSelection() {
        for (mode in SpeakerMode.entries) {
            assertEquals(mode, AppPreferences(autoFull = false, speakerMode = mode).startMode("a", true))
        }
    }
}
