package org.localcaptions.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.*
import org.junit.Test
import org.localcaptions.core.contactHues

class ContactMarkerTest {
    @Test fun trackSplitsOfOneKnownPersonAreOneLabelButAnonymousTracksStaySeparate() {
        fun line(track: String, contact: String?) = UiCaption(id=track, text="слово", speakerId=track, contactId=contact)
        assertEquals(line("a","owner").personKey(),line("b","owner").personKey())
        assertNotEquals(line("a",null).personKey(),line("a","a").personKey())
    }
    @Test fun allCaptionMarkersContrastWithBothReaderInks() {
        for (dark in listOf(false,true)) for (hue in contactHues.keys) {
            val ink = Color(if (dark) 0xFFF4F3ED else 0xFF212220).luminance()
            val bg = contactMarker(hue,dark).luminance()
            assertTrue((maxOf(ink,bg)+.05f)/(minOf(ink,bg)+.05f)>=4.5f)
        }
    }
}
