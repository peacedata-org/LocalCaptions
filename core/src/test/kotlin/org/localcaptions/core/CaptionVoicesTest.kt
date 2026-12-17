package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class CaptionVoicesTest {
    private val a = floatArrayOf(1f, 0f)
    private val b = floatArrayOf(0f, 1f)
    private val final = AsrResult("s", 0, 3000, "один два", isFinal = true)
    private fun audio(start: Long = 0, ms: Int = 3000) = AudioChunk("test", start * 16, 16000, FloatArray(ms * 16))
    private fun match(v: FloatArray) = ContactMatch(if (v[0] == 1f) "a" else "b", .90f, .20f, false)

    @Test fun eitherHalfCanVetoTheWholeAndShortSpeechCannotInheritAName() {
        val voices = CaptionVoices()
        voices.append(audio(ms = 4000))
        fun identify(vararg vectors: FloatArray): Caption {
            val samples = vectors.iterator()
            return voices.attribute(final, { samples.next() }, ::match) { "slot" }!!.single()
        }
        assertNull(identify(a, b, a).contactId)
        assertNull(identify(a, a, b).contactId)
        assertEquals("a", identify(a, a, a).contactId)
        val short = final.copy(startMs = 3000, endMs = 4000)
        assertNull(voices.attribute(short, { a }, ::match) { "slot" }!!.single().speakerId)
    }

    @Test fun boundaryVetoPreventsBothImmediateAndPromotedNames() {
        fun identify(left: FloatArray, right: FloatArray): Pair<String?, String?> {
            val voices = CaptionVoices(CaptionScoring(edge = 68, edgeMs = 1000))
            voices.append(audio())
            val samples = listOf(a, a, a, left, right).iterator()
            var candidate: String? = null
            val caption = voices.attribute(final, { samples.next() }, ::match,
                { _, name -> candidate = name }) { "slot" }!!.single()
            return caption.contactId to candidate
        }
        assertEquals(null to null, identify(b, a))
        assertEquals(null to null, identify(a, b))
        assertEquals("a" to "a", identify(a, a))
    }

    @Test fun smoothingSpendsOnlyTheConfirmedContactsSwitchBudget() {
        val voices = CaptionVoices(CaptionScoring(cutoff = 72, edge = 60, edgeMs = 1200, switchCost = 2))
        fun identify(start: Long, v: FloatArray, score: Float): String? {
            voices.append(audio(start))
            val r = final.copy(startMs = start, endMs = start + 3000)
            return voices.attribute(r, { v }, { match(it).copy(acceptanceScore = score) }) { "slot" }!!.single().contactId
        }
        assertNull(identify(0, a, .71f))
        assertEquals("a", identify(3000, a, .79f))
        assertEquals("a", identify(6000, a, .705f))
        assertNull(identify(9000, a, .705f))
        assertEquals("a", identify(12000, a, .79f))
        assertNull(identify(15000, b, .71f))
        assertEquals("b", identify(18000, b, .79f))
        assertNull(identify(21100, b, .71f)) // PCM gap
    }

    @Test fun splitOnWordBoundaryAndNeverBridgeMissingAudio() {
        val voices = CaptionVoices()
        voices.append(audio())
        val words = listOf(WordTiming("один", 0, 1500), WordTiming("два", 1500, 3000))
        val vectors = listOf(a, b, a, a, a, b, b, b).iterator()
        val cards = voices.attribute(final.copy(words = words), { vectors.next() }, ::match) { "slot" }!!
        assertEquals(listOf("a", "b"), cards.map { it.contactId })
        assertEquals(listOf("один", "два"), cards.map { it.text })
        assertEquals(1500L, cards.first().endMs)
        voices.append(audio(3100))
        assertNull(voices.attribute(final, { error("gap") }, ::match) { "slot" })
    }

    @Test fun lateFinalIsDrainedOnceAndRecognitionPreferenceIsRespected() {
        class Session : LiveCaptionSession() {
            val model = "campplus"
            val version = "zh-en-16k-advanced-2023"
            fun run(enabled: Boolean) {
                preferences = AppPreferences(automaticRecognition = enabled)
                contacts = listOf(Contact.self())
                profiles = listOf(VoiceProfile(contactId = "owner", modelId = model, modelVersion = version,
                    embedding = a, quality = ProfileQuality(3000)))
                advanceLite(audio(), model, version, { error("no VAD") }, { error("no final") })
                acceptResult(final)
                assertNull(visibleCaptions().single().contactId)
                finishLite { a.copyOf() }
                finishLite { error("duplicate") }
            }
        }
        for (enabled in listOf(false, true)) {
            val session = Session()
            session.run(enabled)
            assertEquals(if (enabled) "owner" else null, session.visibleCaptions().single().contactId)
        }
    }
}
