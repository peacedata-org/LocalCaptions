package org.localcaptions.devices.g2

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.map
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.localcaptions.core.*
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/** WebSocket exists only while explicitly enabled. Never binds a wildcard interface. */
internal class G2Bridge(port: Int = G2_PORT) : ExternalAudioSource, CaptionSink, Closeable {
    val ready = java.util.concurrent.CountDownLatch(1)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var audio = Channel<ExternalFrame>(10)
    private var nextSample: Long? = null
    override val frames: Flow<ExternalFrame> get() {
        val input = audio
        return input.receiveAsFlow().map { frame -> synchronized(lock) {
            if (input !== audio) throw CancellationException()
            val gap = frame.gapBefore || nextSample != frame.startSample
            nextSample = frame.startSample + frame.pcm.size
            frame.copy(gapBefore = gap)
        } }
    }
    @Volatile var generation = 0L
        private set
    @Volatile var onControl: (G2Control) -> Unit = {}
    @Volatile var onConnection: (Boolean) -> Unit = {}
    private var client: WebSocket? = null
    private var snapshot = snapshotJson(CaptionSnapshot(emptyList()))
    private val heads = java.util.TreeMap<Long, G2Control.Head>()
    private var sequence: Long? = null
    private var streaming = false
    private var pendingGap = false
    private fun discardAudio() {
        heads.clear()
        generation++
        nextSample = null
        audio.cancel()
        audio = Channel(10)
        snapshot = snapshotJson(CaptionSnapshot(emptyList()))
    }
    fun sink(epoch: Long) = object : CaptionSink {
        override fun publish(snapshot: CaptionSnapshot) = synchronized(lock) {
            if (streaming && epoch == generation) this@G2Bridge.publish(snapshot)
        }
    }
    private val server = object : WebSocketServer(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            synchronized(lock) {
                val replacing = client != null
                client?.close(1000, "replaced")
                client = conn
                sequence = null; streaming = false; pendingGap = false; discardAudio()
                if (replacing) onControl(G2Control.Stop)
                conn.send(snapshot)
            }
            onConnection(true)
        }
        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            val current = synchronized(lock) {
                if (client !== conn) false else {
                    client = null; sequence = null; streaming = false; pendingGap = false; discardAudio()
                    true
                }
            }
            if (current) synchronized(lock) { if (client == null) { onControl(G2Control.Stop); onConnection(false) } }
        }
        override fun onMessage(conn: WebSocket, message: String) {
            if (synchronized(lock) { client !== conn }) return
            val control = parseControl(message) ?: return conn.close(1003, "invalid control")
            synchronized(lock) {
                if (client !== conn) return
                when (control) {
                    is G2Control.Head -> {
                        if (streaming) {
                            heads[control.sample] = control
                            if (heads.size > 16) heads.pollFirstEntry()
                        }
                        return
                    }
                    is G2Control.Start -> { discardAudio(); sequence = null; pendingGap = true; streaming = true }
                    G2Control.Stop -> { discardAudio(); sequence = null; streaming = false; pendingGap = false }
                    G2Control.Gap -> { heads.clear(); sequence = null; pendingGap = true }
                }
            }
            synchronized(lock) {
                if (client !== conn) return
                if (control != G2Control.Gap) clear()
                onControl(control)
            }
        }
        override fun onMessage(conn: WebSocket, message: ByteBuffer) {
            if (synchronized(lock) { client !== conn }) return
            val parsed = parseAudio(message) ?: return conn.close(1003, "invalid audio")
            synchronized(lock) {
                if (client !== conn || !streaming) return
                val previous = sequence
                val gap = pendingGap || (previous != null && parsed.sequence != ((previous + 1) and 0xffffffffL))
                sequence = parsed.sequence; pendingGap = false
                val head = heads.floorEntry(parsed.frame.startSample)?.value
                val frame = parsed.frame.copy(gapBefore = gap, directionWeight = head?.weight ?: 1.0,
                    walking = head?.motion == "walking")
                if (audio.trySend(frame).isFailure) {
                    audio.tryReceive()
                    audio.trySend(frame)
                    runCatching { conn.send("{\"type\":\"gap\"}") }
                }
            }
        }
        override fun onError(conn: WebSocket?, ex: Exception) { /* no audio or transcript in logs */ }
        override fun onStart() { connectionLostTimeout = 10; ready.countDown() }
    }
    val address: InetSocketAddress get() = server.address
    val port: Int get() = server.port
    fun start() {
        server.start()
        scope.launch {
            while (isActive) {
                delay(3_000)
                synchronized(lock) { runCatching { client?.takeUnless { it.hasBufferedData() }?.send(snapshot) } }
            }
        }
    }
    override fun publish(snapshot: CaptionSnapshot) {
        val json = snapshotJson(snapshot)
        synchronized(lock) {
            if (json == this.snapshot && snapshot.captions.isNotEmpty()) return
            this.snapshot = json
            runCatching { client?.takeUnless { it.hasBufferedData() }?.send(json) }
        }
    }
    fun clear() = publish(CaptionSnapshot(emptyList()))
    override fun close() {
        clear()
        synchronized(lock) { client?.close(1000, "stopped"); client = null }
        audio.close()
        scope.cancel()
        server.stop(1_000)
    }
}
