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

    @Test fun manualUnbindingOverridesHistoricalEvidence() {
        store.bindManual("slot", null)
        assertNull(lateCaption(1000).contactId)
    }
}
