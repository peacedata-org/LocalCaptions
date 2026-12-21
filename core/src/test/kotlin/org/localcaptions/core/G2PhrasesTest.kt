package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class G2PhrasesTest {
    private val a = Caption("a:0", 100, 600, "вот", "one", "friend", phraseId = "a")
    private val b = a.copy(id = "a:1", startMs = 600, endMs = 1200, text = "и всё")

    @Test fun showPartialWordsNowButGiveTheSpeakerOneSecondOfAudio() {
        val early = listOf(a).g2Phrases(600).single()
        assertEquals("вот", early.text); assertNull(early.speakerId); assertNull(early.contactId)
        val settled = listOf(a, b).g2Phrases(1200).single()
        assertEquals("вот и всё", settled.text); assertEquals(early.id, settled.id)
        assertEquals("friend", settled.contactId)
        assertEquals("one", listOf(a.copy(isFinal = true)).g2Phrases(600).single().speakerId)
    }

    @Test fun alternatingRolesNeverFragmentOnePhraseOrMergeSeparateReplies() {
        val rows = listOf(a, b.copy(speakerId = G2Owner.SELF), a.copy(id = "c", phraseId = "c")).g2Phrases(2000)
        assertEquals(listOf("a", "c"), rows.map { it.id })
        assertEquals("вот и всё", rows.first().text)
        assertNull(rows.first().speakerId); assertNull(rows.first().contactId)
        assertTrue(rows.first().uncertain)
    }

    @Test fun keepOverlapAnonymousAndNeverDropWords() {
        val row = listOf(a, b.copy(overlap = true)).g2Phrases(2000).single()
        assertTrue(row.overlap); assertNull(row.speakerId); assertEquals("вот и всё", row.text)
    }

    @Test fun profileCanFillMissingRoleButNotOverrideAnExplicitConflict() {
        val mine = a.copy(contactId = "owner")
        for (role in listOf(null, SpeakerRole.OTHER, SpeakerRole.SELF)) {
            val glasses = G2Owner()
            repeat(20) { i -> glasses.add(ExternalFrame(i * 800L, ShortArray(800), null, role)) }
            glasses.vad(16000, 1f)
            val row = glasses.split(mine, "owner", conversation = true).single()
            assertEquals(if (role == SpeakerRole.OTHER) null else G2Owner.SELF, row.speakerId)
            if (role == SpeakerRole.SELF) assertNull(glasses.split(a, "owner", conversation = true).single().speakerId)
        }
    }
}
