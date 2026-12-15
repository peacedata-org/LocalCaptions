package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class ReaderParagraphTest {
    @Test fun sentenceNeedsFinalPunctuationAndPause() {
        fun split(text: String, gap: Long, final: Boolean = true) = startsReaderParagraph("a", "a", text, final, gap)
        for (text in listOf("Да.", "Да?»", "Да!")) {
            assertFalse(split(text, 699)); assertTrue(split(text, 700)); assertFalse(split(text, 700, false))
        }
        assertFalse(split("а потом", 700)); assertTrue(split("а потом", 4000))
    }
    @Test fun speakerChangeSeparatesEvenOverlappingUtterances() {
        assertTrue(startsReaderParagraph("a", "b", "но", false, -50))
    }
}
