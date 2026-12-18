package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class G2OwnerTest {
    private fun replay(speech: Float = 1f, role: (Int) -> Boolean): G2Owner {
        val owner = G2Owner()
        repeat(60) { i ->
            owner.add(ExternalFrame(i * 800L, ShortArray(800), 30, if (role(i)) SpeakerRole.SELF else SpeakerRole.OTHER))
            if (i % 10 == 9) owner.vad((i + 1) * 800L, speech)
        }
        return owner
    }

    private val card = Caption("c", 0, 2000, "один два", "lite", "friend", isFinal = true,
        roleWords = listOf(WordTiming("один", 200, 800), WordTiming("два", 1200, 1800)))

    @Test fun splitsInsideCaptionAndDoesNotTransferGuestNameToOwner() {
        val parts = replay { it < 20 }.split(card, null)
        assertEquals(listOf("один", "два"), parts.map { it.text })
        assertEquals(listOf(G2Owner.SELF, "lite"), parts.map { it.speakerId })
        assertEquals(listOf(null, "friend"), parts.map { it.contactId })
        assertEquals(1000L, parts.first().endMs)
        assertEquals(parts.first().endMs, parts.last().startMs)
    }

    @Test fun ignoresBriefFlipAndUsesOwnerProfileOnlyAsConfirmation() {
        val self = card.copy(contactId = "owner")
        assertEquals("owner", replay { it !in 18..20 }.split(self, "owner").single().contactId)
        val guest = replay { false }.split(self, "owner").single()
        assertNull(guest.contactId)
        assertNull(guest.speakerId)
    }

    @Test fun silenceDoesNotAdmitOwnerOrUncertainContact() {
        val unknown = replay(0f) { true }.split(card.copy(uncertain = true), null).single()
        assertNull(unknown.speakerId)
        assertNull(unknown.contactId)
    }
}
