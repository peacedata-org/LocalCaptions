package org.localcaptions.ui

import org.junit.Assert.*
import org.junit.Test

class ReaderBandTest {
    @Test fun compactHeightDoesNotReserveAnExtraToolbar() {
        assertEquals(78, readerBandHeight(72,78,64)); assertEquals(72,readerBandHeight(72,0,64))
        assertEquals(64,readerBandHeight(0,0,64))
    }
    @Test fun physicalCutoutPositions() {
        fun s(x: Int,w: Int) = StripSpace(x,w)
        assertEquals(ReaderBand(0,listOf(s(48,312))),readerBand(360,48,0,0))
        assertEquals(ReaderBand(0,listOf(s(48,110),s(202,158))),readerBand(360,48,158,202))
        assertEquals(ReaderBand(46,listOf(s(94,266))),readerBand(360,48,-5,46))
        assertEquals(ReaderBand(0,listOf(s(48,264))),readerBand(360,48,312,365))
        assertNull(readerBand(360,48,24,338))
    }
    @Test fun placesLongAndShortNamesOnOppositeSidesBeforeClipping() {
        val spaces = readerBand(360,48,158,202)!!.spaces
        assertEquals(listOf(listOf(1),listOf(0)),chipGroups(listOf(142,84),spaces))
        assertEquals(listOf(emptyList<Int>(),listOf(0)),chipGroups(listOf(180),spaces))
    }
    @Test fun stripDropsOnlyGeneratedTraitsAndPreservesRealContactNames() {
        val c = UiCaption("line",speakerName="Добрая лань · низкий",text="Реплика")
        assertEquals("Добрая лань",c.stripLabel()); assertEquals(c.speakerName,c.copy(contactId="id").stripLabel())
        assertEquals("Я",c.copy(isSelf=true).stripLabel())
    }
}
