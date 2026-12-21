package org.localcaptions.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.ui.UiCaption
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhoneTextTest {
    @Test fun previousPrivateRowsAndIdsAreNotExported() {
        val old = UiCaption("old", text = "До согласия")
        val next = UiCaption("session-id", "speaker-id", "Голос", "Тест", contactId = "contact-id")
        val json = checkNotNull(phoneTextChanges(listOf(old), listOf(old, next)))
        assertFalse(json.contains("До согласия")); assertFalse(json.contains("-id"))
        assertEquals("Тест", JSONObject(json).getJSONArray("changed").getJSONObject(0).getString("text"))
        assertNull(phoneTextChanges(listOf(next), listOf(next)))
        assertTrue(checkNotNull(phoneTextChanges(listOf(next), listOf(next.copy(isSelf = true)))).contains("Я"))
    }
}
