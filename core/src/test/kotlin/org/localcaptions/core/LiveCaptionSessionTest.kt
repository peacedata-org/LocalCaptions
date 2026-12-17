package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class LiveCaptionSessionTest : LiveCaptionSession() {
    private fun lateCaption(end: Long): Caption {
        val span = SpeechSpan(0, end)
        activities.add(SpeakerActivity("slot", 0, end))
        liteVoiceEvidence["slot"] = mutableListOf(span)
        liteAutoEvidence["slot"] = mutableListOf(NamedEvidence("owner", span))
        results["s"] = AsrResult("s", 0, 1000, "Привет", isFinal = true)
        realign()
        return store.allCaptions().single()
    }

    @Test fun delayedFinalAtUnverifiedEdgeStaysVisible() {
        val caption = lateCaption(1000)
        assertTrue(caption.uncertain)
        assertNull(caption.contactId)
    }

    @Test fun delayedFinalWithSurroundingEvidenceRestoresName() {
        lateCaption(6000)
        acceptResult(AsrResult("s", 2500, 3500, "Привет", isFinal = true))
        val caption = store.allCaptions().single()
        assertEquals("owner", caption.contactId)
        assertFalse(caption.uncertain)
    }

    @Test fun partialEvidenceDoesNotNameWholeCaption() {
        val caption = lateCaption(900)
        assertTrue(caption.uncertain)
        assertNull(caption.contactId)
    }

    private fun timedCaption(start: Long = 250): List<Caption> {
        val span = SpeechSpan(start, 6750)
        activities.add(SpeakerActivity("a", 250, 6750))
        liteVoiceEvidence["a"] = mutableListOf(span)
        liteAutoEvidence["a"] = mutableListOf(NamedEvidence("owner", span))
        acceptResult(AsrResult("s", 0, 7000, "Да или нет", listOf(WordTiming("Да", 0, 2000),
            WordTiming("или", 3000, 4000), WordTiming("нет", 5000, 7000)),
            isFinal = true, emissionWordTimings = true))
        return store.allCaptions()
    }

    @Test fun recoverOnlyInteriorWordsWithoutLosingTextOrTime() {
        val captions = timedCaption()
        assertEquals(listOf(null, "owner", null), captions.map { it.contactId })
        assertEquals(listOf(true, false, true), captions.map { it.uncertain })
        assertEquals("Да или нет", captions.joinToString(" ") { it.text })
        assertEquals(listOf(0L, 2500L, 4500L), captions.map { it.startMs })
        assertEquals(listOf(2500L, 4500L, 7000L), captions.map { it.endMs })
    }

    @Test fun missingOuterEvidenceOnlyAllowedOutsideNameMargin() {
        assertEquals("owner", timedCaption(700)[1].contactId)
    }

    @Test fun missingInnerEvidenceBlocksRecovery() {
        assertTrue(timedCaption(701).all { it.uncertain })
    }

    @Test fun competingVoiceInGuardIntervalBlocksRecovery() {
        activities.add(SpeakerActivity("b", 300, 400))
        assertTrue(timedCaption().all { it.uncertain })
    }

    @Test fun manualUnbindingOverridesHistoricalEvidence() {
        store.bindManual("slot", null)
        assertNull(lateCaption(1000).contactId)
    }
}
