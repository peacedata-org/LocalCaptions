package org.localcaptions.devices.g2

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.*
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class G2DiagnosticsTest {
    private val message = """{"type":"diag","ack":2,"frames":50,"retries":1,"displayErrors":0,"visible":true}"""

    @Test fun countersAndVisibilityAreNotCoerced() {
        assertEquals(G2Ack(2, 50, 1, 0, true), parseMessage(message))
        assertNull(parseControl(message))
        for (invalid in listOf("-1", "2147483648", "2.5", "\"50\"", "true", "null")) {
            assertNull(parseMessage(message.replace("50", invalid)))
        }
        assertNull(parseMessage(message.replace(":2,", ":0,")))
        assertNull(parseMessage(message.replace("true", "\"true\"")))
        assertNull(parseMessage(message.replace("retries", "missing")))
    }

    @Test fun onlySuccessfulSendsCanBeAcknowledgedWithinTheSameConnection() {
        val d = G2Diagnostics(7)
        val ack = parseMessage(message) as G2Ack
        d.sent(0)
        d.acknowledge(ack, 0)
        assertTrue(d.stats(0).endsWith("ack=-1 ackAgeMs=-1 frames=-1 retries=-1 displayErrors=-1 visible=unknown"))
        d.sent(1_000_000)
        d.received(2_000_000)
        d.acknowledge(ack, 3_000_000)
        d.acknowledge(ack.copy(ack = 1, frames = 100), 4_000_000)
        assertEquals("G2 stats conn=7 rx=1 tx=2 dropped=0 gap=0 lastRxMs=3 lastTxMs=4 sentId=2 " +
            "ack=2 ackAgeMs=2 frames=50 retries=1 displayErrors=0 visible=true", d.stats(5_000_000))
        val replacement = G2Diagnostics(8)
        replacement.acknowledge(ack, 0)
        assertTrue(replacement.stats(0).contains("sentId=0 ack=-1"))
    }

    @Test fun wireIdIsNotPartOfTheCachedCaptionSnapshot() {
        val row = ExternalCaption("a", ExternalSpeaker("s1", ExternalSpeakerKind.SELF, null),
            "x".repeat(512), true, false, false, false, false, null, "t1")
        val cached = snapshotJson(CaptionSnapshot(List(20) { row }))
        val d = G2Diagnostics(1)
        assertFalse(JSONObject(cached).has("diagId"))
        repeat(2) { i ->
            val wire = d.wire(cached)
            assertTrue(wire.length + 9 <= G2_MESSAGE_LIMIT)
            assertEquals(i + 1, JSONObject(wire).getInt("diagId"))
            assertEquals(wire, d.wire(cached))
            d.sent(0)
        }
    }
}
