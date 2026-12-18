package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class G2OwnerTest {
    @Test fun shortAndMixedProbesCannotEstablishGuestIdentities() {
        val owner = G2Owner("test")
        var calls = 0
        repeat(500) { i ->
            owner.add(ExternalFrame(i * 800L, ShortArray(800), 0, if (i % 10 == 2) SpeakerRole.SELF else SpeakerRole.OTHER))
            if (i % 10 == 9) owner.speech((i + 1) * 800L, if (i < 40) 0f else 1f, FloatArray(8000)) {
                assertTrue(i >= 40)
                calls++
                if (calls % 2 == 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            }
        }
        assertTrue(calls >= 40)
        assertNull(owner.split(card.copy(contactId = null), null).single().speakerId)
    }

    @Test fun guestRevisionsNeedLocalVotesAndStopAfterTwoChangesOr48NewCards() {
        val guests = G2Guests("test")
        val far = card.copy(id = "far", startMs = 90000, endMs = 92000)
        assertNull(guests.label(card, false))
        assertEquals(G2Owner.SELF, guests.label(far, true))
        repeat(42) { i ->
            guests.accept((i + 1) * 500L, FloatArray(8000), 1f, 0f) {
                if (i < 21) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            }
        }
        assertEquals(G2Owner.SELF, guests.label(far, false)) // nearest window is not a vote
        val first = guests.label(card, false)!!
        val later = card.copy(startMs = 15000, endMs = 17000)
        val second = guests.label(later, false)!!
        assertNotEquals(first, second)
        assertEquals(second, guests.label(card, false))
        val old = card.copy(id = "old")
        assertEquals(first, guests.label(old, false))
        repeat(48) { guests.label(card.copy(id = "new:$it"), false) }
        assertEquals(first, guests.label(later.copy(id = "old"), false))
    }

    @Test fun retroactiveGuestNamesSurviveAThirdCluster() {
        val guests = G2Guests("test")
        var end = 0L
        fun feed(id: Int) {
            repeat(2) {
                end += 500
                guests.accept(end, FloatArray(8000), 1f, 0f) { FloatArray(3) { if (it == id) 1f else 0f } }
            }
        }
        repeat(12) { feed(0) }
        assertNull(guests.speaker(0, 2000))
        repeat(10) { feed(1) }
        val first = guests.speaker(0, 2000)!!
        val second = guests.speaker(15000, 17000)!!
        assertNotEquals(voiceName(first), voiceName(second))
        repeat(8) { feed(2) }
        assertEquals(first, guests.speaker(0, 2000))
        assertEquals(second, guests.speaker(15000, 17000))
        assertFalse(guests.speaker(26000, 28000)!! in setOf(first, second))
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

    @Test fun liveSwitchToFullKeepsWearerButDoesNotOverwriteNemotronGuestIds() {
        val owner = G2Owner("test")
        repeat(60) { i ->
            owner.add(ExternalFrame(i * 800L, ShortArray(800), 30, if (i < 20) SpeakerRole.SELF else SpeakerRole.OTHER))
            if (i % 10 == 9) owner.vad((i + 1) * 800L, 1f)
        }
        val unknown = card.copy(contactId = null, speakerId = "nemotron:2")
        assertNull(owner.split(unknown, null).last().speakerId)
        owner.clusterGuests = false
        assertEquals(listOf(G2Owner.SELF, "nemotron:2"), owner.split(unknown, null).map { it.speakerId })
        owner.clusterGuests = true
        assertNull(owner.split(unknown, null).last().speakerId)
    }

    @Test fun splitsInsideCaptionAndDoesNotTransferGuestNameToOwner() {
        val parts = replay { it < 20 }.split(card, null)
        assertEquals(listOf("один", "два"), parts.map { it.text })
        assertEquals(listOf(G2Owner.SELF, "lite"), parts.map { it.speakerId })
        assertEquals(listOf(null, "friend"), parts.map { it.contactId })
        assertEquals(1000L, parts.first().endMs)
        assertEquals(parts.first().endMs, parts.last().startMs)
    }

    @Test fun hidingMyVoiceKeepsGuestsAndAmbiguousSpeechButDictationStillShowsMe() {
        val owner = Contact.self()
        val guest = Contact(name = "Я")
        val mine = card.copy(contactId = owner.id)
        val hide = AppPreferences(hideOwnSpeech = true)
        assertTrue(AppPreferences().showCaption(mine, owner, dictation = false))
        assertFalse(hide.showCaption(mine, owner, dictation = false))
        assertFalse(hide.showCaption(mine.copy(isFinal = false), owner, dictation = false))
        assertTrue(hide.showCaption(mine, owner, dictation = true))
        assertTrue(hide.showCaption(card.copy(contactId = guest.id), guest, dictation = false))
        assertFalse(hide.showCaption(card.copy(contactId = guest.id), guest, dictation = true))
        listOf(mine.copy(speakerId = null), mine.copy(uncertain = true), mine.copy(overlap = true),
            mine.copy(detectedSpeakerIds = listOf("a", "b"))).forEach {
            assertTrue(hide.showCaption(it, owner, dictation = false))
            assertFalse(hide.showCaption(it, owner, dictation = true))
        }
    }

    @Test fun glassesRoleCanIdentifyAnUnknownVoiceButCannotEraseOverlap() {
        val hide = AppPreferences(hideOwnSpeech = true)
        val unknown = card.copy(speakerId = null, contactId = null, uncertain = true)
        val owner = replay { true }
        val self = owner.split(unknown, null).single()
        assertFalse(hide.showCaption(self, null, dictation = false))
        assertTrue(hide.showCaption(self, null, dictation = true))
        val mixed = owner.split(unknown.copy(overlap = true), null).single()
        assertTrue(mixed.overlap)
        assertTrue(hide.showCaption(mixed, null, dictation = false))
        assertFalse(hide.showCaption(mixed, null, dictation = true))
        val parts = replay { it < 20 }.split(card, null)
        assertEquals(listOf("два"), parts.filter { hide.showCaption(it, null, dictation = false) }.map { it.text })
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
