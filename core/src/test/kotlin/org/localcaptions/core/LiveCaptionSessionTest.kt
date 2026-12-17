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

    @Test fun twoThirdsOfNamedTimeSuffices() {
        assertFalse(lateCaption(667).uncertain)
    }

    @Test fun smallerMajorityDoesNotNameTheSpeaker() {
        val caption = lateCaption(666)
        assertTrue(caption.uncertain)
        assertNull(caption.contactId)
    }

    @Test fun emissionSplitRequiresNamedEvidenceAcrossTheEntireGroup() {
        activities.add(SpeakerActivity("a", 0, 500))
        activities.add(SpeakerActivity("b", 500, 1000))
        for (a in activities) {
            val id = a.sessionSpeakerId
            liteVoiceEvidence[id] = mutableListOf(SpeechSpan(a.startMs, a.endMs))
            liteAutoEvidence[id] = mutableListOf(NamedEvidence(id, SpeechSpan(a.startMs, minOf(999, a.endMs))))
        }
        acceptResult(AsrResult("s", 0, 1000, "Да нет", listOf(WordTiming("Да", 0, 400),
            WordTiming("нет", 600, 1000)), isFinal = true, emissionWordTimings = true))
        val captions = store.allCaptions()
        assertEquals(listOf("a", null), captions.map { it.contactId })
        assertEquals(listOf(false, true), captions.map { it.uncertain })
    }

    @Test fun manualUnbindingOverridesHistoricalEvidence() {
        store.bindManual("slot", null)
        assertNull(lateCaption(1000).contactId)
    }
}
