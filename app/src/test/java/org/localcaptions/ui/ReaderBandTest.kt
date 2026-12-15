package org.localcaptions.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderBandTest {
    @Test fun physicalCutoutPositions() {
        assertEquals(ReaderBand(0, 48, 360), readerBand(360, 48, 0, 0))
        assertEquals(ReaderBand(0, 202, 360), readerBand(360, 48, 158, 202))
        assertEquals(ReaderBand(46, 94, 360), readerBand(360, 48, -5, 46))
        assertEquals(ReaderBand(0, 48, 312), readerBand(360, 48, 312, 365))
        assertEquals(null, readerBand(360, 48, 24, 338))
    }
}
