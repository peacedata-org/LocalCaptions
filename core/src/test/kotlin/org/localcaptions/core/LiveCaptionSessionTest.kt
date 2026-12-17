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

    @Test fun delayedFinalKeepsNamedEvidenceAfterSlotDeactivation() {
        val caption = lateCaption(1000)
        assertEquals("owner", caption.contactId)
        assertFalse(caption.uncertain)
    }

    @Test fun partialEvidenceDoesNotNameWholeCaption() {
        val caption = lateCaption(900)
        assertTrue(caption.uncertain)
        assertNull(caption.contactId)
    }

    private fun timedCaption(): List<Caption> {
        val span = SpeechSpan(500, 4500)
        activities.add(SpeakerActivity("a", 500, 4500))
        liteVoiceEvidence["a"] = mutableListOf(span)
        liteAutoEvidence["a"] = mutableListOf(NamedEvidence("owner", span))
        acceptResult(AsrResult("s", 0, 5000, "Да или нет", listOf(WordTiming("Да", 0, 1000),
            WordTiming("или", 2000, 3000), WordTiming("нет", 4000, 5000)),
            isFinal = true, emissionWordTimings = true))
        return store.allCaptions()
    }

    @Test fun recoverOnlyInteriorWordsWithoutLosingTextOrTime() {
        val captions = timedCaption()
        assertEquals(listOf(null, "owner", null), captions.map { it.contactId })
        assertEquals(listOf(true, false, true), captions.map { it.uncertain })
        assertEquals("Да или нет", captions.joinToString(" ") { it.text })
        assertEquals(listOf(0L, 1500L, 3500L), captions.map { it.startMs })
        assertEquals(listOf(1500L, 3500L, 5000L), captions.map { it.endMs })
    }

    @Test fun competingVoiceInGuardIntervalBlocksRecovery() {
        activities.add(SpeakerActivity("b", 700, 800))
        assertTrue(timedCaption().all { it.uncertain })
    }

    @Test fun manualUnbindingOverridesHistoricalEvidence() {
        store.bindManual("slot", null)
        assertNull(lateCaption(1000).contactId)
    }
}
