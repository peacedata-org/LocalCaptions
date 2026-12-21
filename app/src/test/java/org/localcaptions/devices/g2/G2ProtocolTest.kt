package org.localcaptions.devices.g2

import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.localcaptions.core.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class G2ProtocolTest {
    private fun frame(): ByteBuffer = ByteBuffer.allocate(1620).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(1); put(1); put(1); put(0); putInt(7); putLong(800); putShort((-49).toShort()); putShort(800)
        repeat(800) { putShort(it.toShort()) }; flip()
    }
    @Test fun audioAndControlAreValidated() {
        val parsed = checkNotNull(parseAudio(frame()))
        assertEquals(7, parsed.sequence)
        assertEquals(800, parsed.frame.startSample)
        assertEquals(-49, parsed.frame.direction)
        assertEquals(SpeakerRole.SELF, parsed.frame.role)
        assertEquals(799, parsed.frame.pcm.last().toInt())
        assertNull(parseAudio(frame().apply { put(0, 2) }))
        assertNull(parseAudio(frame().apply { put(2, 3) }))
        assertNull(parseAudio(frame().apply { limit(1619) }))
        assertEquals(G2Control.Start(G2Mode.DICTATION), parseControl("{\"type\":\"start\",\"mode\":\"dictation\"}"))
        assertNull(parseControl("""{"type":"start","mode":"bad"}"""))
        assertEquals(G2Control.Head(800, "moving", -12),
            parseControl("""{"type":"head","sample":800,"motion":"moving","roll":-12}"""))
    }
    @Test fun statusIsOptionalAndZeroBatteryIsValid() {
        val empty = CaptionSnapshot(emptyList())
        val json = JSONObject(snapshotJson(empty, 0, "Писк"))
        assertEquals(0, json.getInt("phoneBattery"))
        assertEquals("Писк", json.getString("sound"))
        assertFalse(JSONObject(snapshotJson(empty, -1)).has("phoneBattery"))
        assertFalse(JSONObject(snapshotJson(empty)).has("sound"))
    }
    @Test fun snapshotHasOnlyAllowedFieldsAndLimits() {
        val row = ExternalCaption("a".repeat(90), ExternalSpeaker("s1", ExternalSpeakerKind.VOICE, 21),
            "b".repeat(600), true, false, false, false, true, -49, "t42")
        val json = JSONObject(snapshotJson(CaptionSnapshot(List(4) { row })))
        assertEquals(1, json.getInt("version"))
        assertEquals(4, json.getJSONArray("captions").length())
        val caption = json.getJSONArray("captions").getJSONObject(0)
        assertEquals("t42", caption.getString("turnId"))
        assertEquals(80, caption.getString("speakerName").length)
        assertEquals(512, caption.getString("text").length)
        assertTrue(caption.getBoolean("muted"))
        assertEquals(21, caption.getJSONObject("speaker").getInt("icon"))
    }
    @Test fun recentCaptionsStayOrderedAndKeepThePartialWithinWireBudget() {
        fun encode(padding: String, partial: Int = 24) = snapshotJson(CaptionSnapshot(List(25) { i ->
            ExternalCaption("Я", ExternalSpeaker("s1", ExternalSpeakerKind.SELF, null),
                "$i:$padding", i != partial, false, false, false, false, null, "t${i + 1}")
        }))
        val overlap = JSONObject(encode("\u0001".repeat(600), partial = 1)).getJSONArray("captions")
        assertTrue(overlap.getJSONObject(0).getString("text").startsWith("1:"))
        assertFalse(overlap.getJSONObject(0).getBoolean("isFinal"))
        for (padding in listOf("", "\u0001".repeat(600))) {
            val wire = encode(padding)
            assertTrue(wire.length <= 12_288)
            val rows = JSONObject(wire).getJSONArray("captions")
            if (padding.isEmpty()) assertEquals(20, rows.length()) else assertTrue(rows.length() in 1..19)
            repeat(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                assertEquals("${25 - rows.length() + i}:$padding".take(512), row.getString("text"))
                assertEquals("t${26 - rows.length() + i}", row.getString("turnId"))
                assertEquals(i != rows.length() - 1, row.getBoolean("isFinal"))
            }
        }
    }
    @Test(timeout = 25_000) fun bindsOnlyLoopbackAndReplacesClient() {
        val bridge = G2Bridge(0)
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val heartbeat = CountDownLatch(2)
        fun client() = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
            override fun onOpen(handshake: ServerHandshake) { opened.countDown() }
            override fun onClose(code: Int, reason: String, remote: Boolean) { closed.countDown() }
            override fun onMessage(message: String) { heartbeat.countDown() }
            override fun onError(ex: Exception) {}
        }
        bridge.start()
        try {
            assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
            assertEquals("127.0.0.1", bridge.address.address.hostAddress)
            val first = client()
            assertTrue(first.connectBlocking(5, TimeUnit.SECONDS))
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertTrue(heartbeat.await(5, TimeUnit.SECONDS))
            val second = client()
            try {
                assertTrue(second.connectBlocking(5, TimeUnit.SECONDS))
                assertTrue(closed.await(5, TimeUnit.SECONDS))
            } finally { second.close() }
        } finally { bridge.close() }
    }
}
