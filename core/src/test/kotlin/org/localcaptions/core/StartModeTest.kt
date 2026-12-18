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

    @Test fun glassesUseSavedModeWithoutRequiringAPhoneMicrophoneBenchmark() {
        val full = AppPreferences(speakerMode = SpeakerMode.FULL)
        assertEquals(SpeakerMode.FULL, full.g2StartMode(fullAvailable = true, dictation = false))
        assertEquals(SpeakerMode.LITE, full.g2StartMode(fullAvailable = false, dictation = false))
        val text = full.copy(speakerMode = SpeakerMode.TEXT_ONLY)
        assertEquals(SpeakerMode.TEXT_ONLY, text.g2StartMode(true, false))
        assertEquals(SpeakerMode.LITE, text.g2StartMode(true, true))
        assertEquals(SpeakerMode.LITE, AppPreferences().g2StartMode(true, false))
    }

    @Test fun disabledPreservesManualSelection() {
        for (mode in SpeakerMode.entries) {
            assertEquals(mode, AppPreferences(autoFull = false, speakerMode = mode).startMode("a", true))
        }
    }
}
