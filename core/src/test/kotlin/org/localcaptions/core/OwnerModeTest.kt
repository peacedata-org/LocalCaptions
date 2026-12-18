package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class OwnerModeTest {
    private class Session(enrolled: Boolean = true, automatic: Boolean = true) : LiveCaptionSession() {
        var calls = 0
        init {
            setOwnerOnly(true)
            preferences = AppPreferences(speakerMode = SpeakerMode.OWNER, automaticRecognition = automatic)
            contacts = listOf(Contact.self(), Contact("guest", "Анна"))
            profiles = contacts.filter { enrolled || !it.isSelf }.map { contact ->
                VoiceProfile(contactId = contact.id, modelId = "campplus", modelVersion = "zh-en-16k-advanced-2023",
                    embedding = if (contact.isSelf) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f), quality = ProfileQuality(3000))
            }
        }
        fun hear(mine: Boolean, glasses: Boolean = false, hint: SpeakerRole? = null): Caption {
            if (glasses) g2Owner = G2Owner("test").apply { clusterGuests = false }
            acceptResult(AsrResult("phrase", 200, 1400, "один два", isFinal = true))
            repeat(80) { i ->
                val start = i * 800L
                latestMs = (i + 1) * 50L
                g2Owner?.add(ExternalFrame(start, ShortArray(800), null, hint))
                if (i % 10 == 9) g2Owner?.vad(start + 800, 1f)
                advanceOwner(AudioChunk("session", start, 16000, FloatArray(800) { .1f })) {
                    calls++
                    if (mine) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
                }
            }
            return visibleCaptions(conversation = true).single()
        }
    }

    @Test fun phoneNamesOnlyTheOwnerAndKeepsEveryGuestWord() {
        assertEquals("owner", Session().hear(true).contactId)
        val row = Session().hear(false)
        assertNull(row.speakerId); assertNull(row.contactId); assertEquals("один два", row.text)
    }

    @Test fun glassesCanWorkWithoutEnrollmentAndSkipAllGuestInference() {
        for (s in listOf(Session(enrolled = false), Session(automatic = false))) {
            assertEquals(G2Owner.SELF, s.hear(true, true, SpeakerRole.SELF).speakerId)
            assertEquals(0, s.calls)
        }
        val guest = Session(false).hear(false, true, SpeakerRole.OTHER)
        assertNull(guest.speakerId); assertEquals("один два", guest.text)
    }

    @Test fun profileFillsMissingGlassesRoleAndAbstainsOnConflict() {
        assertEquals(G2Owner.SELF, Session().hear(true, true).speakerId)
        val conflict = Session().hear(true, true, SpeakerRole.OTHER)
        assertNull(conflict.speakerId); assertNull(conflict.contactId)
    }

    @Test fun manualSelectionWorksWithoutFullOrAutoUpgrade() {
        val p = AppPreferences(speakerMode = SpeakerMode.OWNER, fullRealtimeResults = setOf("+key"))
        assertEquals(SpeakerMode.OWNER, p.g2StartMode(false, false))
        assertEquals(SpeakerMode.OWNER, p.startMode("key", true))
    }
}
