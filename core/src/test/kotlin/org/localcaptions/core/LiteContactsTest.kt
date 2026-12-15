package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class LiteContactsTest {
    private val owner = Contact.self()
    private val voice = floatArrayOf(1f, 0f)
    private val profile = VoiceProfile(contactId=owner.id, modelId="cam", modelVersion="1", embedding=voice, quality=ProfileQuality(2000))
    private fun directory(contact: Contact = owner) = LiteContacts("cam", "1", listOf(contact), listOf(profile))
    private fun evidence(score: Float, named: String?) = LiteWindow.Decision.Evidence(SpeechSpan(0,2000),
        floatArrayOf(score, sqrt(1f-score*score)), 1700, named, false, true)

    @Test fun cleanNaturalSpeechCanNameOwnerWithoutNearIdenticalHalvesButCannotHide() {
        fun feed(d: LiteContacts): LiteWindow.Decision.Evidence {
            val window = LiteWindow(); var i = 0
            return (0..19).map { n -> window.accept(AudioChunk("session", n*1600L,16000,FloatArray(1600){.05f}),
                { .76f }, { if (it.size != 24000) voice else evidence(.94f, null).vector.also { v -> if (i++ % 2 == 0) v[1] *= -1 } }, d::probe) }.last() as LiteWindow.Decision.Evidence
        }
        val normal = feed(directory()); assertFalse(normal.strict); assertEquals(owner.id, normal.verifiedContact)
        assertNull(feed(directory(owner.copy(type=ContactType.EXCLUDED))).verifiedContact)
    }

    @Test fun ordinarySlotCanHoldAtPoint55AfterOneMissButNotAfterTwoContraryWindowsOrGap() {
        val d = directory(); val slot = LiteContacts.Slot()
        fun observe(t: Long, score: Float, named: String? = null) = d.observe(slot, evidence(score, named), t)
        assertEquals(owner.id,observe(2000,.8f,owner.id)); assertEquals(owner.id, observe(2800,.8f,owner.id))
        assertNull(observe(3200,.30f)); assertEquals(owner.id,observe(3600,.56f))
        assertNull(observe(4000,.30f)); assertNull(observe(4400,.30f)); assertNull(observe(4800,.56f))
        assertEquals(owner.id,observe(5200,.8f,owner.id)); assertEquals(owner.id,observe(6000,.8f,owner.id))
        assertNull(observe(11000,.58f))
    }
}
