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
    @Test fun unknownAndOverlappingNeverExposeAName() {
        val row = UiCaption("c", "private:1:1", "Имя", "текст", overlap = true)
        val result = G2Snapshots().build(listOf(row), emptySet()).captions.single()
        assertEquals("Речь", result.speakerName)
        assertEquals(ExternalSpeakerKind.UNKNOWN, result.speaker.kind)
        assertNull(result.speaker.icon)
    }
    @Test fun directionUsesMedianOfTimeAlignedFrames() {
        val f = G2Features()
        listOf(-40, -42, 80).forEachIndexed { index, direction ->
            f.add(ExternalFrame(index * 800L, ShortArray(800), direction, SpeakerRole.OTHER))
        }
        assertEquals(-40, f.direction(0, 150))
        assertNull(f.direction(200, 300))
    }
}
