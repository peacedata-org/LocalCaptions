package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class FullNamesTest {
    private class Full(enabled: Boolean = true, excluded: Boolean = false, enrolled: Boolean = true) : LiveCaptionSession() {
        var calls = 0
        init {
            preferences = AppPreferences(automaticRecognition = enabled)
            contacts = listOf(Contact.self(), Contact("a", "Анна", type = if (excluded) ContactType.EXCLUDED else ContactType.NORMAL), Contact("b", "Борис"))
            if (enrolled) profiles = listOf(VoiceProfile(contactId = "a", modelId = "campplus", modelVersion = "zh-en-16k-advanced-2023",
                embedding = floatArrayOf(1f, 0f), quality = ProfileQuality(3000)))
        }
        fun markCompetitor() { activities.add(SpeakerActivity("second", 600, 1000, .98f)) }
        fun speak(score: Float = .95f, overlap: Boolean = false) {
            activities.add(SpeakerActivity("slot", 0, 4000, score, overlap))
            acceptResult(AsrResult("card", 500, 1400, "Привет", isFinal = true))
        }
        fun listen(wearer: Boolean = false) {
            repeat(80) { i ->
                val start = i * 800L
                g2Owner?.add(ExternalFrame(start, ShortArray(800), 0, if (wearer) SpeakerRole.SELF else SpeakerRole.OTHER))
                if (i % 10 == 9) g2Owner?.vad(start + 800, 1f)
                advanceNames(AudioChunk("session", start, 16000, FloatArray(800) { .1f })) {
                    calls++; assertEquals(16000, it.size); floatArrayOf(1f, 0f)
                }
            }
            realign()
        }
        fun row() = visibleCaptions().single()
        fun conflict() {
            recordFullAutoEvidence("slot", "b", SpeechSpan(0, 1400))
            store.bindAutomatic("slot", "b")
        }
    }

    @Test fun delayedNameKeepsTheFullSlotAndTurnAndDoesNotBindOtherIntervals() {
        val s = Full()
        s.speak()
        assertNull(s.row().contactId)
        s.listen()
        assertEquals(7, s.calls)
        assertEquals("a", s.row().contactId)
        assertEquals("card", s.row().id)
        assertEquals("slot", s.row().speakerId)
        assertNull(s.store.binding("slot"))
    }

    @Test fun glassesDecideWearerButKeepARecognizedGuest() {
        for (wearer in listOf(false, true)) {
            val s = Full()
            s.g2Owner = G2Owner("test").apply { clusterGuests = false }
            s.speak(); s.listen(wearer)
            assertEquals(if (wearer) G2Owner.SELF else "slot", s.row().speakerId)
            assertEquals(if (wearer) null else "a", s.row().contactId)
        }
    }

    @Test fun disagreementDoesNotOverwriteManualOrPickBetweenTwoNames() {
        val s = Full()
        s.speak(); s.conflict(); s.listen()
        assertTrue(s.row().uncertain)
        assertNull(s.row().contactId)
        s.store.bindManual("slot", "b"); s.listen()
        assertEquals("b", s.row().contactId)
        s.store.bindManual("slot", null); s.listen()
        assertNull(s.row().contactId)
    }

    @Test fun noNewNameForWeakMixedOrExcludedSpeech() {
        for (s in listOf(Full().apply { speak(.6f) }, Full().apply { speak(overlap = true) }, Full(excluded = true).apply { speak() })) {
            s.listen(); assertNull(s.row().contactId)
        }
    }

    @Test fun lateOverlapWithdrawsTheTrackNameWithoutRemovingTheCaption() {
        val s = Full()
        s.speak(); s.listen()
        assertEquals("a", s.row().contactId)
        s.markCompetitor(); s.listen()
        assertEquals("Привет", s.row().text)
        assertTrue(s.row().uncertain || s.row().overlap)
    }

    @Test fun fullTrackNeedsSettledEvidenceAndNeverCombinesTwoKnownPeople() {
        val track = VoiceTrack(NameTracking())
        repeat(12) { i ->
            track.accept(AudioChunk("session", i * 8000L, 16000, FloatArray(8000) { .1f }), listOf("a", "b")) {
                if (i < 6) floatArrayOf(.95f, .05f) else floatArrayOf(.05f, .95f)
            }
        }
        assertEquals("a", track.fullName(500, 1400))
        assertNull(track.fullName(500, 4000))
        assertNull(track.fullName(500, 800))
        assertNull(track.fullName(4000, 6000))
        track.clear()
        assertNull(track.fullName(500, 1400))
    }

    @Test fun noExtraInferenceWithoutUsableProfilesOrPermission() {
        for (s in listOf(Full(enabled = false), Full(enrolled = false))) {
            s.speak(); s.listen(); assertEquals(0, s.calls); assertNull(s.row().contactId)
        }
    }
}
