package org.localcaptions.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PartialUpdateTest {
    @Test fun neverOfferAnAutomaticFullDownload() {
        assertFalse(canDownloadParts(100L, 100L))
        assertFalse(canDownloadParts(101L, 100L))
        assertFalse(canDownloadParts(0L, 100L))
        assertTrue(canDownloadParts(99L, 100L))
    }

    @Test fun conversationsGlassesAndCalibrationBlockUpdates() {
        val idle = AppUiState()
        assertTrue(idle.updateIdle)
        listOf(
            idle.copy(listening = true), idle.copy(paused = true), idle.copy(busy = true),
            idle.copy(g2Enabled = true), idle.copy(g2Audio = true), idle.copy(phoneFallback = true),
            idle.copy(enrollment = UiEnrollment("owner", calibrating = true)),
            idle.copy(reportRecording = true), idle.copy(devicePlayback = true), idle.copy(dictation = true),
        ).forEach { assertFalse(it.updateIdle) }
    }
}
