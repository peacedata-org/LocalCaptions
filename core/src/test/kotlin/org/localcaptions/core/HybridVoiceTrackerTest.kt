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
}
