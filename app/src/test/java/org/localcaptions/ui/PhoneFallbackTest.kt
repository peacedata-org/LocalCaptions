package org.localcaptions.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneFallbackTest {
    @Test fun fallbackStatusTracksPhoneMicrophoneEvenWithExistingCaptions() {
        val normal = AppUiState(g2Enabled = true, listening = true,
            captions = listOf(UiCaption(id = "1", text = "Тест")))
        assertNull(normal.fallbackStatus)
        val fallback = normal.copy(phoneFallback = true)
        assertEquals("Включён резервный микрофон телефона", fallback.fallbackStatus)
        assertNull(fallback.copy(phoneFallback = false).fallbackStatus)
    }
}
