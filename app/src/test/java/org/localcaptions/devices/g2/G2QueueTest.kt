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
import java.io.File
import org.junit.Assume.assumeTrue
import org.localcaptions.core.AudioChunk
import org.localcaptions.ml.GigaAMV4Asr
import org.localcaptions.ui.UiCaption
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class G2QueueTest {
    // WebSocketServer.stop can block before reaching its timed thread join.
    private fun stop(bridge: G2Bridge, client: WebSocketClient? = null) {
        val shutdown = java.util.concurrent.FutureTask {
            try { client?.closeBlocking() } finally { bridge.close() }
        }
        kotlin.concurrent.thread(isDaemon = true) { shutdown.run() }
        shutdown.get(5, TimeUnit.SECONDS)
    }

    @Test(timeout = 30_000) fun transportLossIsDistinctFromExplicitStopAndServerShutdown() {
        val bridge = G2Bridge(0)
        val events = java.util.concurrent.LinkedBlockingQueue<String>()
        bridge.onControl = { events.add(if (it is G2Control.Start) "start" else "stop") }
        bridge.onTransportLost = { events.add("lost") }
        fun expect(event: String) = assertEquals(event, events.poll(5, TimeUnit.SECONDS))
        fun connect() = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
            override fun onOpen(handshake: ServerHandshake) {}
            override fun onClose(code: Int, reason: String, remote: Boolean) {}
            override fun onError(ex: Exception) {}
            override fun onMessage(message: String) {}
        }.apply {
            assertTrue(connectBlocking(5, TimeUnit.SECONDS))
            send("""{"type":"start","mode":"conversation"}""")
        }
        bridge.start()
        try {
            assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
            val first = connect(); expect("start")
            val second = connect(); expect("lost"); expect("start")
            first.closeBlocking()
            second.closeBlocking(); expect("lost")
            val third = connect(); expect("start")
            third.send("""{"type":"stop"}"""); expect("stop")
            third.closeBlocking()
            connect(); expect("start")
        } finally { stop(bridge) }
        assertTrue(events.isEmpty())
    }

    @Test(timeout = 30_000) fun diagnosticAckAndPrivateCloseReasonOverLoopback() {
        val bridge = G2Bridge(0)
        val log = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val snapshots = java.util.concurrent.LinkedBlockingQueue<Int>()
        val gap = CountDownLatch(1)
        val closed = CountDownLatch(1)
        bridge.onDiagnostic = { log.add(it) }
        bridge.onControl = { if (it == G2Control.Gap) gap.countDown() }
        bridge.onTransportLost = { closed.countDown() }
        bridge.start()
        try {
            assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
            val client = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
                override fun onOpen(handshake: ServerHandshake) {}
                override fun onClose(code: Int, reason: String, remote: Boolean) {}
                override fun onError(ex: Exception) {}
                override fun onMessage(message: String) { snapshots.add(JSONObject(message).getInt("diagId")) }
            }
            assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
            val id = requireNotNull(snapshots.poll(5, TimeUnit.SECONDS))
            client.send("""{"type":"start","mode":"conversation"}""")
            client.send(frame(0))
            client.send("""{"type":"diag","ack":$id,"frames":1,"retries":1,"displayErrors":0,"visible":false}""")
            client.send("""{"type":"gap"}""")
            assertTrue(gap.await(5, TimeUnit.SECONDS))
            assertTrue(bridge.diagnostics()!!.contains(" ack=$id "))
            client.close(1000, "PRIVATE")
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertNull(bridge.diagnostics())
            assertTrue(log.any { it.contains("rx=1 ") && it.contains("frames=1 retries=1") })
            assertTrue(log.any { it.startsWith("G2 close conn=1 code=1000 remote=true") })
            assertFalse(log.any { it.contains("PRIVATE") })
        } finally { stop(bridge) }
    }

    private fun frame(sequence: Int): ByteArray = ByteBuffer.allocate(1620).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(1); put(1); put(0); put(0); putInt(sequence); putLong(sequence * 800L)
        putShort(Short.MIN_VALUE); putShort(800); repeat(800) { putShort(0) }
    }.array()
    @Test(timeout = 90_000) fun publicWavToCaption() = runBlocking {
        val wav = listOf(File("../eval-data/speaker"), File("/eval-data/speaker"))
            .map { File(it, "conversation-0.wav") }.firstOrNull { it.isFile }
        assumeTrue("Public speaker corpus not mounted", wav != null)
        val pcm = ByteBuffer.wrap(wav!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(pcm.getInt(24) == 16000 && pcm.getShort(22).toInt() == 1 && pcm.getShort(34).toInt() == 16)
        pcm.position(44)
        val bridge = G2Bridge(0)
        val started = CountDownLatch(1)
        val text = CountDownLatch(1)
        bridge.onControl = { if (it is G2Control.Start) started.countDown() }
        bridge.start()
        try {
            assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
            val client = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
                override fun onOpen(handshake: ServerHandshake) {}
                override fun onClose(code: Int, reason: String, remote: Boolean) {}
                override fun onError(ex: Exception) {}
                override fun onMessage(message: String) {
                    val caption = JSONObject(message).optJSONArray("captions")?.optJSONObject(0)
                    if (!caption?.optString("text").isNullOrBlank()) text.countDown()
                }
            }
            try {
                assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
                client.send("""{"type":"start","mode":"conversation"}""")
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val mapper = G2Snapshots()
                GigaAMV4Asr(File("src/main/assets/models/gigaam-v4")).use { engine ->
                    engine.start("public")
                    var seq = 0
                    while (pcm.remaining() >= 1600 && text.count > 0) {
                        client.send(frame(seq++).also { pcm.get(it, 20, 1600) })
                        val audio = withTimeout(3000) { bridge.frames.first() }
                        val samples = FloatArray(800) { audio.pcm[it] / 32768f }
                        for (result in engine.acceptAudio(AudioChunk("public", audio.startSample, 16000, samples))) {
                            bridge.publish(mapper.build(listOf(UiCaption("c", null, "Речь", result.text)), emptySet()))
                        }
                    }
                }
                assertTrue(text.await(5, TimeUnit.SECONDS))
            } finally { client.closeBlocking() }
        } finally { stop(bridge) }
    }
    @Test(timeout = 25_000) fun overflowDropsOldestAndMarksDiscontinuity() = runBlocking {
        val bridge = G2Bridge(0)
        val started = CountDownLatch(1)
        val pong = CountDownLatch(1)
        val invalid = CountDownLatch(1)
        bridge.onControl = { if (it is G2Control.Start) started.countDown() }
        bridge.start()
        assertEquals("127.0.0.1", bridge.address.address.hostAddress)
        assertTrue(bridge.ready.await(5, TimeUnit.SECONDS))
        val client = object : WebSocketClient(URI("ws://127.0.0.1:${bridge.port}")) {
            override fun onOpen(handshake: ServerHandshake) {}
            override fun onClose(code: Int, reason: String, remote: Boolean) {}
            override fun onMessage(message: String) { if (JSONObject(message).optJSONArray("captions") == null) invalid.countDown() }
            override fun onWebsocketPong(conn: org.java_websocket.WebSocket, frame: org.java_websocket.framing.Framedata) {
                pong.countDown()
            }
            override fun onError(ex: Exception) {}
        }
        try {
            assertTrue(client.connectBlocking(5, TimeUnit.SECONDS))
            client.send("{\"type\":\"start\",\"mode\":\"conversation\"}")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val sent = G2_AUDIO_FRAMES + 2
            repeat(sent) { client.send(frame(it)) }
            client.sendPing()
            assertTrue(pong.await(5, TimeUnit.SECONDS))
            assertEquals(1L, invalid.count)
            val received = withTimeout(5_000) { bridge.frames.take(G2_AUDIO_FRAMES).toList() }
            assertEquals(2 * 800L, received.first().startSample)
            assertEquals((sent - 1) * 800L, received.last().startSample)
            assertTrue(received.first().gapBefore)
            assertFalse(received.last().gapBefore)
            client.send(frame(sent)); client.send(frame(sent + 2))
            val afterGap = withTimeout(5_000) { bridge.frames.take(2).toList() }
            assertFalse(afterGap[0].gapBefore)
            assertTrue(afterGap[1].gapBefore)
        } finally { stop(bridge, client) }
    }
}
