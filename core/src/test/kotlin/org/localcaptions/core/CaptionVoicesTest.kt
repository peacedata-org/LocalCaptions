package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class CaptionVoicesTest {
    private val a = floatArrayOf(1f, 0f)
    private val b = floatArrayOf(0f, 1f)
    private val final = AsrResult("s", 0, 3000, "один два", isFinal = true)
    private fun audio(start: Long = 0, ms: Int = 3000) = AudioChunk("test", start * 16, 16000, FloatArray(ms * 16) { .1f })

    @Test fun splitsTwoVoicesAndRefusesAudioAcrossAGap() {
        val voices = CaptionVoices()
        voices.append(audio())
        val words = listOf(WordTiming("один", 0, 1500), WordTiming("два", 1500, 3000))
        val vectors = listOf(a, b, a, b).iterator()
        val cards = voices.attribute(final.copy(words = words), { vectors.next() }) { if (it.vector[0] == 1f) "x" else "y" }!!
        assertEquals(listOf("x", "y"), cards.map { it.speakerId })
        assertEquals(listOf("один", "два"), cards.map { it.text })
        assertEquals(1500L, cards.first().endMs)
        voices.append(audio(3100))
        assertNull(voices.attribute(final, { error("gap") }) { "slot" })
    }

    private class Session(private val voice: (Long) -> FloatArray, enabled: Boolean = true) : LiveCaptionSession() {
        var readings = 0
        private var now = 0L
        init {
            preferences = AppPreferences(automaticRecognition = enabled)
            contacts = listOf(Contact.self())
            profiles = listOf(VoiceProfile(contactId = "owner", modelId = "campplus", modelVersion = "zh-en-16k-advanced-2023",
                embedding = floatArrayOf(1f, 0f), quality = ProfileQuality(3000)))
            registry = SpeakerIdRegistry("test")
        }
        fun listen(until: Long) {
            while (now < until) {
                latestMs = now + 100
                advanceLite(AudioChunk("test", now * 16, 16000, FloatArray(1600) { .1f }), "campplus", "zh-en-16k-advanced-2023",
                    { error("no VAD") }, { readings++; voice(now) })
                now += 100
            }
        }
        fun hear(result: AsrResult) = acceptResult(result)
        fun samples() = historySamples.take()
        fun finish() = finishLite { floatArrayOf(0f, 1f) }
    }

    @Test fun nameAppearsWhileThePersonIsStillTalking() {
        val session = Session({ a })
        session.listen(1500)
        session.hear(AsrResult("s", 600, 1400, "Привет"))
        assertNull(session.visibleCaptions().single().contactId)
        session.listen(3000)
        assertEquals("owner", session.visibleCaptions().single().contactId)
        assertFalse(session.visibleCaptions().single().isFinal)
        assertEquals(5, session.readings) // Twice a second once the first second is in.
    }

    @Test fun namedSpeechKeepsOneVoiceSample() {
        val session = Session({ a })
        session.hear(AsrResult("s", 500, 3500, "Привет", isFinal = true))
        session.listen(7000)
        val caption = session.visibleCaptions().single()
        assertEquals("owner", caption.contactId)
        assertEquals(3000L, session.samples().getValue(caption.speakerId!!).quality.cleanSpeechMs)
    }

    @Test fun unsureSpeechGetsAnUncertainVoiceWithASample() {
        // Likelier the owner than a stranger, but never sure enough for a name.
        val session = Session({ floatArrayOf(.451f, .8925f) })
        session.hear(AsrResult("s", 500, 3500, "Привет", isFinal = true))
        session.listen(7000)
        val caption = session.visibleCaptions().single()
        assertNull(caption.contactId)
        assertTrue(caption.uncertain)
        assertTrue(caption.speakerId!! in session.samples())
    }

    @Test fun wordsNearASpeakerChangeStayUnnamedAndTextIsKept() {
        val session = Session({ if (it < 5500) a else b })
        session.listen(12_000)
        val words = (0 until 11).map { WordTiming("w$it", it * 1000L, it * 1000L + 900) }
        session.hear(AsrResult("s", 0, 10_900, words.joinToString(" ") { it.text }, words, isFinal = true, emissionWordTimings = true))
        session.finish()
        val captions = session.visibleCaptions()
        assertEquals(words.joinToString(" ") { it.text }, captions.joinToString(" ") { it.text })
        val named = captions.filter { it.contactId == "owner" }
        assertTrue(named.isNotEmpty() && named.all { it.endMs <= 5000 })
    }

    @Test fun recognitionPreferenceIsRespectedAndCostsNothing() {
        val session = Session({ a }, enabled = false)
        session.hear(AsrResult("s", 200, 2900, "Привет", isFinal = true))
        session.listen(3000)
        session.finish()
        assertNull(session.visibleCaptions().single().contactId)
        assertEquals(0, session.readings)
    }
}
