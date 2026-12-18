package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class CaptionAlignmentTest {
    private val aligner = CaptionAligner()
    private val result = AsrResult("segment", 0, 1000, "Как дела хорошо", isFinal = true)
    private fun a(id: String, start: Long, end: Long, overlap: Boolean = false) = SpeakerActivity(id, start, end, overlap = overlap)
    @Test fun assignsCleanSingleSpeakerWithSufficientCoverage() {
        assertEquals("one", aligner.align(result, listOf(a("one", 0, 900))).single().speakerId)
    }
    @Test fun partialCoverageStaysVisibleAndUncertain() {
        val c = aligner.align(result, listOf(a("one", 0, 500))).single()
        assertNull(c.speakerId); assertTrue(c.uncertain)
    }
    @Test fun liteColoursGappedSingleSpeakerButNotConflictsOrInsufficientCoverage() {
        val lite = CaptionAligner.lite()
        val evidence = listOf(a("one", 0, 250), a("one", 500, 800))
        assertEquals("one", lite.align(result, evidence).single().speakerId)
        assertNull(lite.align(result, evidence.take(1)).single().speakerId)
        assertNull(lite.align(result, evidence + a("two", 800, 810)).single().speakerId)
        assertNull(lite.align(result, evidence + a("two", 100, 200)).single().speakerId)
    }
    @Test fun untimedSpeakerChangeDoesNotGuessTextSplit() {
        val c = aligner.align(result, listOf(a("one", 0, 500), a("two", 500, 1000))).single()
        assertNull(c.speakerId); assertEquals(result.text, c.text); assertTrue(c.uncertain)
        assertEquals(listOf("one", "two"), c.detectedSpeakerIds)
        assertFalse(c.overlap)
    }
    @Test fun sequentialSlotsAreOnlyActivityMetadataAndNeverSuppressTheWholeText() {
        val excluded = Contact(id = "excluded", name = "Не показывать", type = ContactType.EXCLUDED)
        val c = aligner.align(result, listOf(a("one", 0, 400), a("two", 400, 700), a("one", 700, 1000))).single()
        assertEquals(listOf("one", "two"), c.detectedSpeakerIds)
        assertNull(c.speakerId)
        assertNull(c.contactId)
        val store = SessionCaptionStore()
        store.bindAutomatic("one", excluded.id)
        store.bindAutomatic("two", excluded.id)
        store.upsert(c)
        val visible = store.visibleCaptions(listOf(excluded)).single()
        assertEquals(result.text, visible.text)
        assertEquals(listOf("one", "two"), visible.detectedSpeakerIds)
        assertNull(visible.contactId)
    }
    @Test fun evenBriefOtherSpeakerPreventsEntireSegmentSuppression() {
        val c = aligner.align(result, listOf(a("one", 0, 990), a("two", 990, 1000))).single()
        assertNull(c.speakerId)
    }
    @Test fun overlapHasNoFalseSingleSpeakerAttribution() {
        val c = aligner.align(result, listOf(a("one", 0, 1000), a("two", 400, 600))).single()
        assertTrue(c.overlap); assertTrue(c.uncertain); assertNull(c.speakerId)
        assertTrue(c.detectedSpeakerIds.isEmpty())
    }
    @Test fun uncertainSingleSlotHasNoSpeakerChangeMetadata() {
        val c = aligner.align(result, listOf(a("one", 0, 300))).single()
        assertTrue(c.uncertain)
        assertNull(c.speakerId)
        assertTrue(c.detectedSpeakerIds.isEmpty())
    }
    @Test fun explicitModelOverlapFlagIsRespected() {
        assertTrue(aligner.align(result, listOf(a("one", 0, 1000, true))).single().overlap)
    }
    @Test fun duplicateActivityDoesNotDoubleCoverage() {
        val c = aligner.align(result, listOf(a("one", 0, 400), a("one", 0, 400))).single()
        assertNull(c.speakerId)
    }
    @Test fun reliableWordTimesPermitSplittingAtSpeakerBoundary() {
        val words = listOf(WordTiming("Как", 0, 200), WordTiming("дела", 200, 500), WordTiming("Хорошо", 600, 1000))
        val captions = aligner.align(result.copy(words = words, exactWordTimings = true),
            listOf(a("one", 0, 500), a("two", 500, 1000)))
        assertEquals(listOf("one", "two"), captions.map { it.speakerId })
        assertEquals(listOf("Как дела", "Хорошо"), captions.map { it.text })
        assertEquals(listOf(0L, 600L), captions.map { it.startMs })
    }
    @Test fun emissionTimesSplitFinalConflictsWithoutConfidentIdentity() {
        val words = listOf(WordTiming("Как", 0, 200), WordTiming("дела", 200, 400), WordTiming("хорошо", 600, 1000))
        val timed = result.copy(words = words, emissionWordTimings = true)
        val activities = listOf(a("one", 0, 500), a("two", 500, 1000))
        val captions = aligner.align(timed, activities)
        assertEquals(result.text, captions.joinToString(" ") { it.text })
        assertEquals(listOf("one", "two"), captions.map { it.speakerId })
        assertEquals(listOf(0L, 500L), captions.map { it.startMs })
        assertEquals(listOf(500L, 1000L), captions.map { it.endMs })
        assertTrue(captions.all { it.uncertain })
        assertEquals(1, aligner.align(timed.copy(isFinal = false), activities).size)
        assertEquals(1, aligner.align(timed, listOf(a("one", 0, 1000))).size)
    }
    @Test fun overlapHidesOnlyTheWordsItTouches() {
        val words = listOf(WordTiming("Как", 0, 300), WordTiming("дела", 400, 600), WordTiming("хорошо", 700, 1000))
        val timed = result.copy(words = words, emissionWordTimings = true)
        val captions = aligner.align(timed, listOf(a("one", 0, 1000), a("two", 700, 1000)))
        assertEquals(result.text, captions.joinToString(" ") { it.text })
        assertEquals(listOf("one", null), captions.map { it.speakerId })
        assertEquals(listOf(false, true), captions.map { it.overlap })
        assertEquals(1, aligner.align(timed, listOf(a("one", 0, 1000), a("two", 0, 1000))).size)
    }
    @Test fun emissionPauseDoesNotCarryKnownColorIntoUnidentifiedSpeech() {
        val timed = AsrResult("long", 0, 3000, "Да. Нет.",
            listOf(WordTiming("Да.", 0, 900), WordTiming("Нет.", 2000, 3000)),
            isFinal = true, emissionWordTimings = true)
        val captions = CaptionAligner.lite().align(timed, listOf(a("one", 0, 1600)))
        assertEquals(listOf("one", null), captions.map { it.speakerId })
        assertEquals(timed.text, captions.joinToString(" ") { it.text })
        assertEquals(3000L, captions.last().endMs)
    }
    @Test fun estimatedAndMalformedWordTimingsAreNotUsedToSplit() {
        val words = listOf(WordTiming("Как", 0, 700), WordTiming("дела", 200, 1000))
        val activities = listOf(a("one", 0, 500), a("two", 500, 1000))
        assertEquals(1, aligner.align(result.copy(words = words), activities).size)
        assertEquals(1, aligner.align(result.copy(words = words, exactWordTimings = true), activities).size)
    }
    @Test fun blankPartialDoesNotCreateEmptyCard() {
        assertTrue(aligner.align(result.copy(text = "  "), emptyList()).isEmpty())
    }
}
