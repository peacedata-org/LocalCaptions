package org.localcaptions.ml

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GigaAmLoopTest {
    @Test fun detectsCompletedCyclesAcrossSentenceBoundaries() {
        assertTrue(hasGigaAmLoop("До этого. Пришла, пришла! Пришла пришла."))
        assertTrue(hasGigaAmLoop("Hmm okay. Hmm, OKAY! hmm okay…"))
        assertTrue(hasGigaAmLoop("Раз два раз два раз два тр"))
    }

    @Test fun ignoresIncompleteSuffixAndOrdinaryRepetition() {
        assertFalse(hasGigaAmLoop("да да да да")) // last token could still become «давай»
        assertFalse(hasGigaAmLoop("да да да давай."))
        assertFalse(hasGigaAmLoop("Hmm okay. Hmm okay."))
        assertFalse(hasGigaAmLoop("Раз два раз два три два."))
        assertFalse(hasGigaAmLoop("Да да да да. Дальше другая фраза."))
        assertFalse(hasGigaAmLoop("…?!"))
    }
}
