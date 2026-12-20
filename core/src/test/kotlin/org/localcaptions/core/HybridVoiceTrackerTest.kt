package org.localcaptions.core

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class HybridVoiceTrackerTest {
    private fun basis(index: Int, dim: Int = 16): FloatArray = FloatArray(dim) { if (it == index) 1f else 0f }

    private fun mix(a: FloatArray, wa: Float, b: FloatArray, wb: Float): FloatArray =
        normalizeEmbedding(FloatArray(a.size) { a[it] * wa + b[it] * wb })

    private fun tone(samples: Int, amplitude: Float, freqHz: Double = 220.0): FloatArray =
        FloatArray(samples) { (amplitude * sin(2.0 * PI * freqHz * it / 16_000.0)).toFloat() }

    @Test
    fun farFieldGuestTrackBoostsRecognitionWhileStrangerStaysUnnamed() {
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true))
        val guestProfile = basis(0)
        val otherProfile = basis(1)
        val strangerVec = basis(2)
        // Simulate channel-shifted live guest voice: cosine 0.42 to enrollment, consistent with itself (1.0).
        val liveGuestVec = mix(guestProfile, 0.42f, basis(3), 0.907f)
        // Wait: to verify the pooled track, its 2s pooled vector needs >= 0.68 to profile while 1s is noisy (~0.42).
        val noisyGuest1s = mix(guestProfile, 0.40f, basis(3), 0.916f)
        val cleanGuest2s = mix(guestProfile, 0.78f, basis(3), 0.625f)
        val profiles = mapOf("guest" to listOf(guestProfile), "other" to listOf(otherProfile))
        val contacts = listOf("guest", "other")

        // 0..7 s: guest speaks at far-field amplitude (-28 dB ~ 0.04)
        for (sec in 0 until 7) {
            val chunk = AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.04f))
            tracker.accept(chunk, contacts, profiles, ownerId = null) { pcm ->
                if (pcm.size >= 32_000) cleanGuest2s else noisyGuest1s
            }
        }
        // 7..11 s: stranger speaks at far-field amplitude
        for (sec in 7 until 11) {
            val chunk = AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.04f))
            tracker.accept(chunk, contacts, profiles, ownerId = null) { strangerVec }
        }
        tracker.flush()

        // After 3 pure 2s segments (~4-5s), guest's noisy 1s voice (0.40 direct) is boosted by its verified same-mic track!
        assertEquals("guest", tracker.name(5_000, 6_000))
        // Stranger MUST stay unnamed!
        assertNull(tracker.name(8_500, 10_000))
        // Neither far-field speaker should be flagged as wearer.
        assertFalse(tracker.isWearer(2_000, 5_000))
        assertFalse(tracker.isWearer(8_000, 10_000))
        // Suppress unused warning on liveGuestVec
        assertTrue(liveGuestVec.isNotEmpty())
    }

    @Test
    fun wearerSpeechIsDetectedAndHiddenFromVisibleCaptions() {
        val owner = Contact.self("Я")
        val guest = Contact(id = "g1", name = "Аня")
        val ownerVec = basis(0)
        val guestVec = basis(1)
        val saved = listOf(
            VoiceProfile(contactId = owner.id, modelId = "campplus", modelVersion = "zh-en-16k-advanced-2023",
                embedding = ownerVec, quality = ProfileQuality(2000)),
            VoiceProfile(contactId = guest.id, modelId = "campplus", modelVersion = "zh-en-16k-advanced-2023",
                embedding = guestVec, quality = ProfileQuality(2000)),
        )
        val session = object : LiveCaptionSession(
            naming = NameTracking(useHybrid = true, glassesMode = true, hideWearer = true, emissionLagMs = 200),
        ) {
            init { contacts = listOf(owner, guest); profiles = saved }
            fun feed(chunk: AudioChunk, vec: FloatArray) = advanceLite(chunk, "campplus", "zh-en-16k-advanced-2023", { 1f }, { vec })
            fun push(r: AsrResult) = acceptResult(r)
            fun done(vec: FloatArray) = finishLite { vec }
        }

        // 0..4 s: loud wearer speech (-10 dB ~ amplitude 0.45)
        for (sec in 0 until 4) {
            session.feed(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.45f)), ownerVec)
        }
        // 4..8 s: far-field guest speech (-28 dB ~ amplitude 0.05)
        for (sec in 4 until 8) {
            session.feed(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.05f)), guestVec)
        }
        session.done(guestVec)

        session.push(AsrResult("seg-w", 1_000, 3_000, "Моя фраза", isFinal = true))
        session.push(AsrResult("seg-g", 5_000, 7_000, "Ответ гостя", isFinal = true))

        val visible = session.visibleCaptions()
        assertEquals(listOf("Ответ гостя"), visible.map { it.text })
        assertEquals("g1", visible.single().contactId)
    }

    @Test
    fun wearerStaysHiddenInAnHourLongTalkAndAcrossGapsUntilTheClockRestarts() {
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true))
        fun second(sec: Int, wearer: Boolean, contacts: List<String> = emptyList()) = tracker.accept(
            AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, if (wearer) .45f else .05f)),
            contacts, contacts.associateWith { listOf(basis(1)) }, null,
        ) { basis(if (wearer) 0 else 1) }
        for (sec in 0 until 4) second(sec, wearer = true)
        for (sec in 4 until 3_600) second(sec, wearer = false)
        assertTrue(tracker.isWearer(1_000, 3_000))
        assertFalse(tracker.isWearer(6_000, 8_000))

        // Lost audio, then a newly saved contact: both restart the tracking.
        for (sec in 3_610 until 3_614) second(sec, wearer = true)
        for (sec in 3_614 until 3_618) second(sec, wearer = false, contacts = listOf("guest"))
        for (start in listOf(1_000L, 3_611_000L)) assertTrue(tracker.isWearer(start, start + 2_000))
        for (start in listOf(6_000L, 3_615_500L)) assertFalse(tracker.isWearer(start, start + 1_500))

        for (sec in 0 until 4) second(sec, wearer = false)
        assertFalse(tracker.isWearer(1_000, 3_000))
        assertFalse(tracker.isWearer(3_611_000, 3_613_000))
    }

    @Test
    fun enrollmentAugmentProducesFiniteRmsMatchedAudio() {
        val pcm = tone(16_000, 0.2f, 440.0)
        val aug = EnrollmentAugment.farFieldGlasses(pcm)
        assertEquals(pcm.size, aug.size)
        assertTrue(aug.all { it.isFinite() && it in -1f..1f })
        val rmsIn = kotlin.math.sqrt(pcm.sumOf { (it * it).toDouble() } / pcm.size)
        val rmsOut = kotlin.math.sqrt(aug.sumOf { (it * it).toDouble() } / aug.size)
        assertEquals(rmsIn, rmsOut, 0.03)
    }

    @Test
    fun wearerHintTriggersFastWearerDetectionEvenForQuietWearerSpeech() {
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true))
        val guestVec = basis(0)
        val profiles = mapOf("guest" to listOf(guestVec))
        // Feed moderate-amplitude speech (-26 dB ~ 0.05) with positive GigaAM L1 wearer hints (every 160 ms).
        for (ms in 160L..3200L step 160L) tracker.offerWearerHint(ms, 3.0)
        for (sec in 0 until 4) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.05f)), listOf("guest"), profiles, null) { basis(1) }
        }
        tracker.flush()
        assertTrue(tracker.isWearer(1_000, 2_500))
    }

    @Test
    fun unknownStrangersReceiveDistinctNeutralGuestNumbersAndCanExportProfiles() {
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true))
        val guest1 = basis(0)
        val guest2 = basis(1)

        // 0..12 s: Stranger 1 speaks at far-field amplitude (-26 dB ~ 0.07) -> >= 6 clean 2s segments
        for (sec in 0 until 12) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.07f)), emptyList(), emptyMap(), null) { guest1 }
        }
        // 12..18 s: Stranger 2 speaks at far-field amplitude
        for (sec in 12 until 18) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.07f)), emptyList(), emptyMap(), null) { guest2 }
        }
        tracker.flush()

        assertEquals(1, tracker.guestNumber(4_000, 10_000))
        assertEquals(2, tracker.guestNumber(15_000, 17_000))
        val exported = tracker.exportGuestProfiles(1, maxSamples = 5)
        assertEquals(5, exported.size)
        assertTrue(exported.all { cosine(it, guest1) > 0.99 })
        // Guest 2 spoke only 6s (< 6 clean spaced 2s segments), so export returns empty until enough clean speech accumulates.
        assertTrue(tracker.exportGuestProfiles(2).isEmpty())
    }

    @Test
    fun namedGuestIsRecognizedAndTheirNumberNeverPassesToAnotherVoice() {
        val session = object : LiveCaptionSession(naming = NameTracking(useHybrid = true, glassesMode = true)) {
            var sec = 0
            fun talk(seconds: Int, voice: FloatArray) = repeat(seconds) {
                advanceLite(AudioChunk("s", sec++ * 16_000L, 16_000, tone(16_000, .07f)), "campplus", "zh-en-16k-advanced-2023", { 1f }, { voice.copyOf() })
            }
            fun caption(id: String, start: Long, end: Long): Caption {
                acceptResult(AsrResult(id, start, end, id, isFinal = true))
                return visibleCaptions().single { it.text == id }
            }
            fun save(contact: Contact, samples: List<VoiceProfile>) {
                contacts = contacts + contact; profiles = profiles + samples; clearLiteAudio(sameVoices = true)
            }
            fun loseAudio() { sec += 5; clearLiteAudio() }
        }
        session.talk(5, basis(0))
        assertTrue(session.guestProfiles("guest:1", "anna").isEmpty())
        session.talk(9, basis(0))
        assertEquals("guest:1", session.caption("before", 10_000, 12_000).speakerId)
        val samples = session.guestProfiles("guest:1", "anna")
        assertEquals(5, samples.size)
        assertTrue(samples.all { it.contactId == "anna" && cosine(it.embedding, basis(0)) > .99 })

        // Saving restarts the naming, not the voices: Anna is named, the next person is number 2.
        session.save(Contact(id = "anna", name = "Анна"), samples)
        session.talk(8, basis(0))
        assertEquals("anna", session.caption("after", 18_000, 20_000).contactId)
        session.talk(12, basis(1))
        session.caption("second", 30_000, 32_000).let { assertEquals("guest:2" to null, it.speakerId to it.contactId) }
        session.loseAudio()
        session.talk(12, basis(2))
        assertEquals("guest:3", session.caption("third", 47_000, 49_000).speakerId)
    }

    @Test
    fun wearerCalibrationHidesWearerFromSecondZero() {
        val wearerVec = basis(0)
        val cal = WearerCalibration(embedding = wearerVec, rmsDb = -13.0)
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true, wearerCalibration = cal))
        // Even moderate-volume wearer speech (-17 dB ~ amplitude 0.20) with no guest contrast yet is detected immediately.
        for (sec in 0 until 3) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.20f)), emptyList(), emptyMap(), null) { wearerVec }
        }
        tracker.flush()
        assertTrue(tracker.isWearer(1_000, 2_500))
        assertFalse(tracker.wearerMismatch())
    }

    @Test
    fun wearerMismatchTriggersWhenDifferentPersonWearsGlasses() {
        val calibratedWearer = basis(0)
        val differentWearer = basis(1)
        val cal = WearerCalibration(embedding = calibratedWearer, rmsDb = -13.0)
        val tracker = HybridVoiceTracker(NameTracking(useHybrid = true, glassesMode = true, wearerCalibration = cal))
        // Different person wears the glasses and speaks loudly (-10 dB ~ amplitude 0.45) for 6 s (>= 3 spaced 2s segments).
        for (sec in 0 until 6) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.45f)), emptyList(), emptyMap(), null) { differentWearer }
        }
        tracker.flush()
        assertTrue(tracker.wearerMismatch())
        // Even while mismatched, their loud close-talk speech is still safely hidden.
        assertTrue(tracker.isWearer(2_000, 5_000))
    }

    @Test
    fun uncertainHoldMsSuppressesFreshUncertainCardsUntilElapsed() {
        val session = object : LiveCaptionSession(
            naming = NameTracking(useHybrid = true, glassesMode = true, uncertainHoldMs = 550L),
        ) {
            fun setClock(ms: Long) { latestMs = ms }
            fun push(r: AsrResult) = acceptResult(r)
        }
        session.setClock(1_200L)
        session.push(AsrResult("seg-1", 1_000L, 1_200L, "Привет", isFinal = false))
        // Only 200 ms elapsed (< 550 ms) and uncertain -> held back!
        assertTrue(session.visibleCaptions().isEmpty())

        session.setClock(1_600L)
        // 600 ms elapsed (>= 550 ms) -> now visible!
        assertEquals(listOf("Привет"), session.visibleCaptions().map { it.text })
    }

    @Test
    fun redimnet2PresetUsesLowerCosineThresholdsAndAcceptsFarFieldMatches() {
        val redim = NameTracking.forModel(NameTracking.REDIMNET_MODEL, glassesMode = true)
        assertEquals(0.40f, redim.floor)
        assertEquals(0.65, redim.verifyPoolTh, 1e-6)
        assertEquals(0.45, redim.verifySegTh, 1e-6)
        assertEquals(0.30f, redim.directVeto)
        assertEquals(0.45, redim.trackJoin, 1e-6)
        assertEquals(0.42, consistentTakesMinimum(NameTracking.REDIMNET_MODEL), 1e-6)
        assertEquals(0.50f, MatchThresholds.forModel(NameTracking.REDIMNET_MODEL).ordinarySimilarity)

        // With ReDimNet2-B3 thresholds, a far-field guest at cosine ~0.48 is reliably named
        // while a stranger at cosine ~0.25 stays unnamed.
        val tracker = HybridVoiceTracker(redim)
        val guest = basis(0)
        val stranger = basis(1)
        val profiles = mapOf("guest" to listOf(guest))
        val farGuest = mix(guest, 0.48f, basis(2), 0.877f)
        val farStranger = mix(guest, 0.25f, stranger, 0.968f)

        for (sec in 0 until 6) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.05f)), listOf("guest"), profiles, ownerId = null) { farGuest }
        }
        for (sec in 6 until 12) {
            tracker.accept(AudioChunk("s", sec * 16_000L, 16_000, tone(16_000, 0.05f)), listOf("guest"), profiles, ownerId = null) { farStranger }
        }
        tracker.flush()

        assertEquals("guest", tracker.name(2_000, 4_000))
        assertNull(tracker.name(8_000, 10_000))
    }
}
