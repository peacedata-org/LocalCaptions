package org.localcaptions.devices.g2

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class G2QueueTest {
    private fun frame(sequence: Int): ByteArray = ByteBuffer.allocate(1620).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(1); put(1); put(0); put(0); putInt(sequence); putLong(sequence * 800L)
        putShort(Short.MIN_VALUE); putShort(800); repeat(800) { putShort(0) }
    }.array()
    @Test(timeout = 25_000) fun overflowDropsOldestAndMarksDiscontinuity() = runBlocking {
        val bridge = G2Bridge(0)
        val started = CountDownLatch(1)
        val overflow = CountDownLatch(2)
        bridge.onControl = { if (it is G2Control.Start) started.countDown() }
        bridge.start()
        assertEquals("127.0.0.1", bridge.address.address.hostAddress)
        assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
        val client = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
            override fun onOpen(handshake: ServerHandshake) {}
            override fun onClose(code: Int, reason: String, remote: Boolean) {}
            override fun onMessage(message: String) { if (message.contains("\"gap\"")) overflow.countDown() }
            override fun onError(ex: Exception) {}
        }
        try {
            assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
            client.send("{\"type\":\"start\",\"mode\":\"conversation\"}")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(12) { client.send(frame(it)) }
            assertTrue(overflow.await(5, TimeUnit.SECONDS))
            val received = withTimeout(5_000) { bridge.frames.take(10).toList() }
            assertEquals(2 * 800L, received.first().startSample)
            assertEquals(11 * 800L, received.last().startSample)
            assertTrue(received.first().gapBefore)
            assertFalse(received.last().gapBefore)
            client.send(frame(12)); client.send(frame(14))
            val afterGap = withTimeout(5_000) { bridge.frames.take(2).toList() }
            assertFalse(afterGap[0].gapBefore)
            assertTrue(afterGap[1].gapBefore)
        } finally { client.close(); bridge.close() }
    }
}
