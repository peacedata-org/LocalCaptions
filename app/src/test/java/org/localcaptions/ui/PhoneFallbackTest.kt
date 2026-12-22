package org.localcaptions.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneFallbackTest {
    @Test fun notificationTracksPacketsAndBackup() {
        val waiting = AppUiState(g2Enabled = true, listening = true)
        assertEquals("Ожидание звука с очков", waiting.g2NotificationInput)
        val active = waiting.copy(g2Audio = true)
        assertEquals("Микрофон очков Even G2", active.g2NotificationInput)
        val backup = active.copy(phoneFallback = true)
        assertEquals("Микрофон телефона · резервный", backup.g2NotificationInput)
        assertEquals("Микрофон очков Even G2", backup.copy(phoneFallback = false).g2NotificationInput)
        assertEquals("Разговор на паузе", backup.copy(paused = true).g2NotificationInput)
        assertEquals("Разговор завершён", active.copy(g2Stopped = true).g2NotificationInput)
    }

    @Test fun fallbackStatusTracksPhoneMicrophoneEvenWithExistingCaptions() {
        val normal = AppUiState(g2Enabled = true, listening = true,
            captions = listOf(UiCaption(id = "1", text = "Тест")))
        assertNull(normal.fallbackStatus)
        val fallback = normal.copy(phoneFallback = true)
        assertEquals("Включён резервный микрофон телефона", fallback.fallbackStatus)
        assertNull(fallback.copy(phoneFallback = false).fallbackStatus)
    }
}
