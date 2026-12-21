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

    @Test fun calibrationIsBoundToOneExactGlassesProfileAndWearer() {
        fun take(id: String, contact: String = "owner", model: String = "campplus") = VoiceProfile(
            id, contact, model, "zh-en-16k-advanced-2023", floatArrayOf(1f, 0f), ProfileQuality(4000))
        val selected = AppPreferences(wearerContactId = "owner", wearerRmsDb = -18f)
        val profile = take("g2:sample")
        assertNull(selected.glassesCalibration(listOf(profile))) // legacy phone RMS is not a G2 calibration
        val calibrated = selected.copy(wearerProfileId = profile.id)
        assertEquals(-18.0, calibrated.glassesCalibration(listOf(profile))!!.rmsDb, 0.001)
        assertNull(calibrated.glassesCalibration(listOf(take("phone"))))
        assertNull(calibrated.glassesCalibration(listOf(take(profile.id, "guest"))))
        assertNull(calibrated.glassesCalibration(listOf(take(profile.id, model = "redimnet2-b3"))))
        assertNull(calibrated.selectWearer("guest").wearerRmsDb)
        assertNull(calibrated.selectWearer("guest").wearerProfileId)
        assertEquals(calibrated, calibrated.selectWearer("owner"))
    }

    @Test fun alternateGlassesModelCannotUseThePhoneVectorEvenWithIdenticalDimensions() {
        val p = AppPreferences(wearerContactId = "owner", wearerRmsDb = -15f, wearerProfileId = "g2:test")
        val b3 = VoiceProfile("g2:test", "owner", "redimnet2-b3", "vox2-lm-16k-onnx", floatArrayOf(1f, 0f), ProfileQuality(4000))
        val saved = listOf(b3)
        assertNull(p.glassesCalibration(saved))
        assertNull(p.glassesCalibration(saved, b3.modelId, "old"))
        assertNotNull(p.glassesCalibration(saved, b3.modelId, b3.modelVersion))
        val session = object : LiveCaptionSession() {
            fun feed(id: String, version: String): Int {
                contacts = listOf(Contact.self()); profiles = saved; setOwnerOnly(true)
                var calls = 0
                advanceOwner(AudioChunk("test", 0, 16000, FloatArray(16000) { .1f }), id, version) {
                    calls++; floatArrayOf(1f, 0f)
                }
                return calls
            }
        }
        assertEquals(0, session.feed("campplus", "zh-en-16k-advanced-2023"))
        assertEquals(0, session.feed(b3.modelId, "old"))
        assertEquals(1, session.feed(b3.modelId, b3.modelVersion))
    }

    @Test fun hybridCanLabelMissingRoleWithoutHidingOrSplittingThePhrase() {
        val owner = G2Owner()
        repeat(30) { i -> owner.add(ExternalFrame(i * 800L, ShortArray(800), null, null)) }
        owner.vad(24000, 1f)
        val unknown = Caption("one", 0, 1300, "один два", uncertain = true)
        val labeled = owner.split(unknown, null, conversation = true, wearer = true).single()
        assertEquals(G2Owner.SELF, labeled.speakerId)
        assertEquals(unknown.text, labeled.text)
        assertNull(owner.split(unknown.copy(overlap = true), null, conversation = true, wearer = true).single().speakerId)
    }

    @Test fun manualSelectionWorksWithoutFullOrAutoUpgrade() {
        val p = AppPreferences(speakerMode = SpeakerMode.OWNER, fullRealtimeResults = setOf("+key"))
        assertEquals(SpeakerMode.OWNER, p.g2StartMode(false, false))
        assertEquals(SpeakerMode.OWNER, p.startMode("key", true))
    }
}
