package org.localcaptions.devices.g2

import org.junit.Assert.*
import org.junit.Test
import org.localcaptions.core.*
import org.localcaptions.ui.UiCaption

class G2SnapshotsTest {
    @Test fun mapsTracksWithoutExposingIdsAndKeepsMuted() {
        val mapper = G2Snapshots()
        val voice = UiCaption("c", "session-secret:1:1", voiceName("session-secret:1:1"), "текст")
        val contact = UiCaption("d", "session-secret:1:2", "Анна", "да", contactId = "database-secret")
        val self = UiCaption("e", "session-secret:1:3", "имя", "я", isSelf = true)
        val result = mapper.build(listOf(voice, contact, self), setOf(voice.speakerId!!)).captions
        assertEquals(listOf("s1", "s2", "s3"), result.map { it.speaker.id })
        assertEquals(listOf(ExternalSpeakerKind.VOICE, ExternalSpeakerKind.CONTACT, ExternalSpeakerKind.SELF), result.map { it.speaker.kind })
        assertEquals(voiceIcon(voice.speakerId!!), result[0].speaker.icon)
        assertNull(result[1].speaker.icon)
        assertTrue(result[0].muted)
        assertEquals("Я", result[2].speakerName)
        assertEquals("s1", mapper.build(listOf(voice), emptySet()).captions.single().speaker.id)
    }
    @Test fun repeatedWordsKeepDistinctIdsAcrossFinalizationAndLateSpeakerCorrections() {
        val mapper = G2Snapshots()
        val first = UiCaption("private:first", text = "д", isFinal = false, uncertain = true)
        val partial = mapper.build(listOf(first), emptySet()).captions.single()
        val final = first.copy(text = "да", isFinal = true)
        val second = final.copy(id = "private:second")
        val rows = mapper.build(listOf(final, second), emptySet()).captions
        assertEquals("t1", partial.turnId)
        assertEquals(listOf(partial.turnId, "t2"), rows.map { it.turnId })
        val self = final.copy(speakerId = G2Owner.SELF, uncertain = false, isSelf = true)
        val corrected = mapper.build(listOf(self, second), emptySet()).captions
        assertEquals(rows.map { it.turnId }, corrected.map { it.turnId })
        assertEquals(ExternalSpeakerKind.SELF, corrected.first().speaker.kind)
        assertEquals(rows.last().speaker, corrected.last().speaker)
        assertEquals("t2", mapper.build(listOf(second), emptySet()).captions.single().turnId)
        assertEquals("t1", G2Snapshots().build(listOf(second), emptySet()).captions.single().turnId)
    }

    @Test fun emptyDisplayClearsTheGlassesWithoutLosingTurnIds() {
        val mapper = G2Snapshots()
        val rows = listOf(UiCaption("me", G2Owner.SELF, "Я", "да", isSelf = true))
        val before = mapper.build(rows, emptySet())
        assertTrue(mapper.build(emptyList(), emptySet()).captions.isEmpty())
        assertEquals(before, mapper.build(rows, emptySet()))
    }

    @Test fun ownerOnlyKeepsGuestDirectionsOnOneNeutralTrackWithoutNamesOrMutes() {
        val mapper = G2Snapshots()
        val guest = UiCaption("a", "slot1", "Анна", "раз", contactId = "secret")
        val self = UiCaption("b", "slot2", "владелец", "два", isSelf = true)
        val input = listOf(guest, self, guest.copy(id = "c", speakerId = "slot3", contactId = null),
            self.copy(id = "d", overlap = true), self.copy(id = "e", uncertain = true))
        val before = mapper.build(input, emptySet()) { 45 }.captions
        val rows = mapper.build(input, setOf("slot1", G2Owner.SELF), ownerOnly = true) { if (it.id == "a") -45 else 30 }.captions
        assertEquals(before.map { it.turnId }, rows.map { it.turnId })
        assertEquals(input.map { it.text }, rows.map { it.text })
        assertEquals("Я", rows[1].speakerName)
        assertEquals(ExternalSpeakerKind.SELF, rows[1].speaker.kind)
        assertEquals(listOf(-45, null, 30, 30, 30), rows.map { it.direction })
        assertTrue(rows.all { !it.muted && it.speaker.icon == null })
        assertTrue(rows.filterIndexed { i, _ -> i != 1 }.all {
            it.speaker == rows.first().speaker && it.speaker.kind == ExternalSpeakerKind.UNKNOWN && it.speakerName == "Собеседник"
        })
    }

    @Test fun unknownAndOverlappingNeverExposeAName() {
        val row = UiCaption("c", "private:1:1", "Имя", "текст", overlap = true)
        val result = G2Snapshots().build(listOf(row), emptySet()).captions.single()
        assertEquals("Собеседник", result.speakerName)
        assertEquals(ExternalSpeakerKind.UNKNOWN, result.speaker.kind)
        assertNull(result.speaker.icon)
    }
    @Test fun walkingRaisesOnlyExternalGateAndRoleIsSoft() {
        val f = G2Features()
        fun voiced(role: SpeakerRole?, walking: Boolean, speech: Float): Boolean {
            f.clear()
            f.add(ExternalFrame(0, ShortArray(800) { 120 }, 25, role, walking = walking))
            f.vad(800, speech)
            return f.voiced(0, 50)
        }
        assertTrue(voiced(SpeakerRole.OTHER, false, .6f))
        assertFalse(voiced(null, true, .6f))
        assertTrue(voiced(SpeakerRole.SELF, false, .3f))
        assertFalse(voiced(SpeakerRole.SELF, false, 0f))
        assertEquals(.24, G2Control.Head(0, "walking", -50).weight, .0001)
        assertEquals(.35, G2Control.Head(0, "moving", 25).weight, .0001)
    }
    @Test fun directionRejectsWideSpreadAndWeightsTimeAlignedFrames() {
        val f = G2Features()
        listOf(-40, -42, 80).forEachIndexed { index, direction ->
            f.add(ExternalFrame(index * 800L, ShortArray(800), direction, SpeakerRole.OTHER))
        }
        assertEquals(-41, f.direction(0, 100))
        assertNull(f.direction(0, 150))
        f.clear()
        f.add(ExternalFrame(0, ShortArray(800), 30, null, directionWeight = .5))
        f.add(ExternalFrame(800, ShortArray(800), 0, null))
        assertEquals(10, f.direction(0, 100))
        assertNull(f.direction(200, 300))
    }
}
