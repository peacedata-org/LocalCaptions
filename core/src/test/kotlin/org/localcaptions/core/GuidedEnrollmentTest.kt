package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class GuidedEnrollmentTest {
    @Test fun phrasesAreShortVariedAndDistinct() {
        val set = enrollmentPhrases.toSet()
        assertEquals(6, set.size)
        assertTrue(set.all { it.split(' ').size in 5..12 })
        val text = set.joinToString().lowercase()
        assertTrue("аеёиоуыэюясшщжчцрлмн?!".all { it in text })
    }
    @Test fun needsTwoCleanSeconds() {
        val r = EnrollmentReport(2000, 0f, .05f, null, emptySet())
        assertTrue(acceptsEnrollmentPhrase(r))
        assertFalse(acceptsEnrollmentPhrase(r.copy(cleanSpeechMs = 1999)))
        assertFalse(acceptsEnrollmentPhrase(r.copy(clippingFraction = .001f)))
        for (issue in EnrollmentIssue.entries) assertFalse(acceptsEnrollmentPhrase(r.copy(issues = setOf(issue))))
    }
    @Test fun mergesConsistentSamplesAndRejectsAnOutlierBeforeCountingDuration() {
        fun sample(x: Float, y: Float) = VoiceProfile(contactId="a", modelId="m", modelVersion="1",
            embedding=floatArrayOf(x,y), quality=ProfileQuality(2000))
        val clean = List(5) { sample(1f, 0f) }; val other = sample(0f,1f)
        assertEquals(12000L, enrollmentConsensus(clean + clean.first())!!.quality.cleanSpeechMs)
        val result = enrollmentConsensus(clean + other)!!
        assertArrayEquals(floatArrayOf(1f,0f), result.embedding, .0001f)
        assertEquals(10000L, result.quality.cleanSpeechMs)
        assertNull(enrollmentConsensus(clean.drop(1) + other))
        val averaged = enrollmentConsensus(List(3) { sample(1f, .4f) } + List(3) { sample(1f, -.4f) })!!
        assertArrayEquals(floatArrayOf(1f, 0f), averaged.embedding, .0001f)
    }
}
