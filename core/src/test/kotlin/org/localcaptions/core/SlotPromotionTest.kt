package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class SlotPromotionTest {
    private val store = SessionCaptionStore()
    private val tracks = SlotPromotion()
    private var time = 0L

    private fun add(candidate: String? = "self", direct: String? = null, voice: String = "self",
        margin: Float = .2f, slot: String = "one") {
        val card = Caption("$time", time, time + 2000, "слова", slot, direct, true)
        time = card.endMs
        store.upsert(card)
        tracks.observe(card, if (voice == "self") floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f),
            candidate, store) { ContactMatch(voice, .95f, margin, true) }
    }

    private fun names() = store.allCaptions().map { it.contactId }

    @Test fun corroborateOnlyEligibleCardsAndUndoOnlyTrackDecisions() {
        add(); add(null)
        assertEquals(listOf(null, null), names())
        add(null, "self")
        assertEquals(listOf("self", null, "self"), names())
        add(null, voice = "other")
        assertEquals("self", names().first())
        add(null, voice = "other")
        assertEquals(listOf(null, null, "self", null, null), names())
        add()
        assertNull(names().last())
    }

    @Test fun marginResetOtherSlotsAndExplicitManualUnbindVetoPromotion() {
        add(); add(); add(margin = .15f); add(slot = "two")
        assertTrue(names().all { it == null })
        tracks.clear()
        add(); add()
        assertTrue(names().all { it == null })
        store.bindManual("one", null)
        add()
        assertTrue(store.undoLastBinding())
        assertTrue(names().all { it == null })
    }
}
