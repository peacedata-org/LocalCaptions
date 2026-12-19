package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class GuidedEnrollmentTest {
    @Test fun variedPhrasesAndOrderedKaraoke() {
        assertEquals(12,enrollmentPhrases.toSet().size)
        val prompt = "Ты возьмёшь на рынок сумку и кошелёк?"
        val matches = matchedWords(prompt,"ты возьмешь НА рынак сумку и кошелек")
        assertEquals((0..6).toSet(),matches); assertTrue(phraseRead(prompt,matches))
        assertFalse(phraseRead(prompt,matchedWords(prompt,"чай на столе")))
        assertEquals(setOf(0), matchedWords("да да", "да")); assertEquals(1, matchedWords("утро вечера", "вечера утро").size)
    }
    @Test fun needsVadAndCleanSpeechEvenWithCorrectText() {
        val r = EnrollmentReport(1500,.001f,.01f,null, emptySet())
        assertTrue(acceptsEnrollmentPhrase(r)); assertFalse(acceptsEnrollmentPhrase(r.copy(cleanSpeechMs=1499)))
        for (issue in EnrollmentIssue.entries) assertFalse(acceptsEnrollmentPhrase(r.copy(issues=setOf(issue))))
    }
    @Test fun onlyConsistentTakesContributeSecondsAndViews() {
        fun p(x: Float,y: Float) = VoiceProfile(contactId="a",modelId="m",modelVersion="1",embedding=floatArrayOf(x,y),quality=ProfileQuality(2000))
        val profiles = List(10) { p(1f,0f) } + p(0f,1f)
        val accepted = consistentTakes(profiles); assertEquals((0..9).toList(),accepted)
        val takes = List(11) { FloatArray(50){ .2f } }; val seen = mutableListOf<FloatArray>()
        val views = enrollmentViews(profiles,takes,accepted) { seen += it; floatArrayOf(1f,0f) }
        assertEquals(8,views.size); assertEquals(20_000,views.first().quality.cleanSpeechMs.toInt()); assertTrue(seen.all { it.all { v -> v==0f } })
        assertEquals(9,enrollmentViews(profiles,List(11) { FloatArray(24_000){ .2f } },accepted) { floatArrayOf(1f,0f) }.size)
        assertThrows(IllegalArgumentException::class.java) { enrollmentViews(profiles,takes,accepted.drop(1)) { error("too short") } }
    }
    @Test fun gainMeterAndAcousticConditions() {
        val x = FloatArray(16000) { (.01*sin(it*.06)).toFloat() }; val initial = x.copyOf()
        assertEquals(0f,enrollmentLevel(FloatArray(10)),0f); assertTrue(enrollmentLevel(x) in .25f.. .45f)
        normalizeTake(x); assertTrue(enrollmentLevel(x) > .7f); assertTrue(x.max()<=.94f)
        for (view in AcousticView.entries) { val y = acousticCopy(x,view,3); assertFalse(x.contentEquals(y)); assertTrue(y.all { it.isFinite() && abs(it)<=1 }) }
        assertTrue(acousticCopy(x,AcousticView.FAST,0).size < x.size); assertTrue(acousticCopy(x,AcousticView.SLOW,0).size > x.size)
        initial[0]=1f; normalizeTake(initial); assertTrue(initial.max()<=.94001f)
    }
}
