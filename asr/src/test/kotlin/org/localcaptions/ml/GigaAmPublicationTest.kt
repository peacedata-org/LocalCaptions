package org.localcaptions.ml

import org.junit.Assert.*
import org.junit.Test

class GigaAmPublicationTest {
    private fun ends(vararg pieces: String): IntArray {
        var count = 0
        return pieces.map { count += it.length; count }.toIntArray()
    }

    @Test fun sentenceEndWaitsForFollowingWordAndThenDrainsInOrder() {
        assertNull(GigaAmPublication.nextSentenceBoundary("Да.", 0, ends("Да", "."), false))
        val text = "Да. нет?"
        val boundaries = ends("Да", ".", " нет", "?")
        assertEquals(3, GigaAmPublication.nextSentenceBoundary(text, 0, boundaries, false))
        assertNull(GigaAmPublication.nextSentenceBoundary(text, 3, boundaries, false))
        assertEquals(8, GigaAmPublication.nextSentenceBoundary(text, 3, boundaries, true))
    }

    @Test fun completeEllipsisAndQuoteTokensStayInOneSentence() {
        assertEquals(5, GigaAmPublication.nextSentenceBoundary("Да... нет", 0, ends("Да", "...", " нет"), false))
        assertEquals(5, GigaAmPublication.nextSentenceBoundary("Да... нет", 0, ends("Да", ".", ".", ".", " нет"), false))
        assertEquals(4, GigaAmPublication.nextSentenceBoundary("Да\". нет", 0, ends("Да", "\".", " нет"), false))
    }

    @Test fun decimalAndDateDotsDoNotFinalizeNumbers() {
        assertNull(GigaAmPublication.nextSentenceBoundary("В 15.30", 0, ends("В", " ", "1", "5", ".", "3", "0"), true))
        assertEquals(16, GigaAmPublication.nextSentenceBoundary("Дата 09.12.2026.", 0,
            ends("Дата", " ", "0", "9", ".", "1", "2", ".", "2", "0", "2", "6", "."), true))
    }

    @Test fun emissionIntervalsFollowTokensAndMergeSharedFrames() {
        val text = "Да. как дела?"
        val boundaries = ends("Да", ".", " как", " де", "ла", "?")
        val words = GigaAmPublication.emissionWords(text, 0, text.length, boundaries,
            intArrayOf(0, 1, 1, 4, 5, 6), 100, 100, 380)
        assertEquals(listOf("Да. как", "дела?"), words.map { it.text })
        assertEquals(listOf(100L, 260L), words.map { it.startMs })
        assertEquals(listOf(180L, 380L), words.map { it.endMs })
    }

    @Test fun durationSplitChoosesFirstCompleteWordBoundaryAfterFiveSeconds() {
        assertEquals(11, GigaAmPublication.durationBoundary("Пять секунд новая", 0,
            ends("Пять", " секунд", " новая"), intArrayOf(0, 100, 130), 0, 125))
    }
}
