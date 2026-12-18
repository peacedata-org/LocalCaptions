package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class G2OwnerTest {
    @Test fun excludesMixedAndSilentBlocksFromGuestWindows() {
        val owner = G2Owner("test")
        var calls = 0
        repeat(100) { i ->
            owner.add(ExternalFrame(i * 800L, ShortArray(800), 0, if (i == 22) SpeakerRole.SELF else SpeakerRole.OTHER))
            if (i % 10 == 9) owner.speech((i + 1) * 800L, if (i == 59) 0f else 1f, FloatArray(8000)) {
                assertEquals(32000, it.size)
                calls++
                floatArrayOf(1f, 0f)
            }
        }
        assertEquals(1, calls)
    }

    @Test fun retroactiveGuestNamesSurviveAThirdCluster() {
        val guests = G2Guests("test")
        var end = 0L
        fun feed(id: Int) {
            repeat(2) {
                end += 500
                guests.accept(end, FloatArray(8000)) { FloatArray(3) { if (it == id) 1f else 0f } }
            }
        }
        repeat(4) { feed(0) }
        assertNull(guests.speaker(1000))
        repeat(3) { feed(1) }
        val first = guests.speaker(1000)!!
        val second = guests.speaker(6000)!!
        assertNotEquals(voiceName(first), voiceName(second))
        repeat(3) { feed(2) }
        assertEquals(first, guests.speaker(1000))
        assertEquals(second, guests.speaker(6000))
        assertFalse(guests.speaker(9000)!! in setOf(first, second))
        assertNull(guests.speaker(20000))
    }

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
