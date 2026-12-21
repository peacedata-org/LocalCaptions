package org.localcaptions

import android.media.AudioAttributes
import org.junit.Assert.*
import org.junit.Test
import org.localcaptions.ui.AppUiState
import org.localcaptions.ui.UiEnrollment

class PlaybackServiceTest {
    @Test fun onlyMediaGamesAndUnknownAreCaptured() {
        assertEquals(setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN), playbackUsages)
        assertFalse(AudioAttributes.USAGE_VOICE_COMMUNICATION in playbackUsages)
        assertFalse(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY in playbackUsages)
    }

    @Test fun consentCannotTakeOverAnotherSession() {
        val idle = AppUiState()
        assertTrue(idle.canStartPlayback())
        assertFalse(idle.copy(listening = true).canStartPlayback())
        assertFalse(idle.copy(paused = true).canStartPlayback())
        assertTrue(idle.copy(paused = true, devicePlayback = true).canStartPlayback())
        assertFalse(idle.copy(busy = true).canStartPlayback())
        assertFalse(idle.copy(enrollment = UiEnrollment("sample")).canStartPlayback())
        assertFalse(idle.copy(g2Enabled = true).canStartPlayback())
        assertFalse(idle.copy(preferences = idle.preferences.copy(g2Enabled = true)).canStartPlayback())
    }
}
