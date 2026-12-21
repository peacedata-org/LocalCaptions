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

internal const val G2_AUDIO_FRAMES = 40 // 2 s of 50 ms audio

/** WebSocket exists only while explicitly enabled. Never binds a wildcard interface. */
internal class G2Bridge(port: Int = G2_PORT) : ExternalAudioSource, CaptionSink, Closeable {
    val ready = java.util.concurrent.CountDownLatch(1)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var audio = Channel<ExternalFrame>(G2_AUDIO_FRAMES)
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
    @Volatile var onTransportLost: () -> Unit = {}
    private var stopped = false
    @Volatile var onFailure: () -> Unit = {}
    @Volatile var onSent: (String) -> Unit = {}
    private var lastFrameNs: Long? = null

    // null: no client; MAX_VALUE: client has not sent audio yet.
    fun frameAgeMs(): Long? = synchronized(lock) {
        if (client == null) null else lastFrameNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: Long.MAX_VALUE
    }
    private var client: WebSocket? = null
    private var latest = CaptionSnapshot(emptyList())
    private var battery: Int? = null
    private var sound: String? = null
    private var snapshot = snapshotJson(latest)
    fun status(percent: Int?, signal: String?) = synchronized(lock) {
        if (battery == percent && sound == signal) return@synchronized
        battery = percent; sound = signal
        if (streaming) publish(latest)
    }
    private val heads = java.util.TreeMap<Long, G2Control.Head>()
    private var sequence: Long? = null
    private var streaming = false
    private var pendingGap = false
    private fun discardAudio() {
        lastFrameNs = null
        heads.clear()
        generation++
        nextSample = null
        audio.cancel()
        audio = Channel(G2_AUDIO_FRAMES)
        latest = CaptionSnapshot(emptyList())
        sound = null
        snapshot = snapshotJson(latest, battery)
    }
    private fun disconnect() {
        val lost = streaming
        sequence = null; streaming = false; pendingGap = false; discardAudio()
        if (lost) onTransportLost()
    }
    fun sink(epoch: Long) = object : CaptionSink {
        override fun publish(snapshot: CaptionSnapshot) = synchronized(lock) {
            if (streaming && epoch == generation) this@G2Bridge.publish(snapshot)
        }
    }
    private val server = object : WebSocketServer(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            val previous = synchronized(lock) {
                if (stopped) return
                val old = client
                client = conn
                disconnect()
                conn.send(snapshot); onSent(snapshot)
                old
            }
            previous?.close(1000, "replaced")
        }
        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            android.util.Log.i("G2", "closed code=$code remote=$remote reason=$reason")
            synchronized(lock) {
                if (client !== conn) return
                client = null
                disconnect()
            }
        }
        override fun onMessage(conn: WebSocket, message: String) {
            if (synchronized(lock) { client !== conn }) return
            // Ignore malformed or unknown control messages: a stray head reading must not drop the session.
            val control = parseControl(message) ?: return android.util.Log.w("G2", "ignored control: ${message.take(120)}").let { }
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
                if (control != G2Control.Gap) clear()
                onControl(control)
            }
        }
        override fun onMessage(conn: WebSocket, message: ByteBuffer) {
            if (synchronized(lock) { client !== conn }) return
            val parsed = parseAudio(message) ?: return conn.close(1003, "invalid audio").also { android.util.Log.w("G2", "invalid audio frame, ${message.remaining()} bytes") }
            synchronized(lock) {
                if (client !== conn || !streaming) return
                val previous = sequence
                val gap = pendingGap || (previous != null && parsed.sequence != ((previous + 1) and 0xffffffffL))
                sequence = parsed.sequence; pendingGap = false
                val head = heads.floorEntry(parsed.frame.startSample)?.value
                val frame = parsed.frame.copy(gapBefore = gap, directionWeight = head?.weight ?: 1.0,
                    walking = head?.motion == "walking")
                lastFrameNs = System.nanoTime()
                // Drop the oldest frame on overflow. Only snapshots go to the plugin: any other
                // message fails its snapshot decoder and makes it reconnect.
                if (audio.trySend(frame).isFailure) {
                    audio.tryReceive()
                    audio.trySend(frame)
                }
            }
        }
        override fun onError(conn: WebSocket?, ex: Exception) { if (conn == null) onFailure() }
        override fun onStart() { connectionLostTimeout = 10; ready.countDown() }
    }
    val address: InetSocketAddress get() = server.address
    val port: Int get() = server.port
    fun start() {
        server.start()
        scope.launch {
            while (isActive) {
                delay(3_000)
                synchronized(lock) { runCatching { client?.takeUnless { it.hasBufferedData() }?.let { it.send(snapshot); onSent(snapshot) } } }
            }
        }
    }
    override fun publish(snapshot: CaptionSnapshot) {
        synchronized(lock) {
            latest = snapshot
            val json = snapshotJson(snapshot, battery, sound)
            if (json == this.snapshot && snapshot.captions.isNotEmpty()) return
            this.snapshot = json
            runCatching { client?.takeUnless { it.hasBufferedData() }?.let { it.send(json); onSent(json) } }
        }
    }
    fun clear() = publish(CaptionSnapshot(emptyList()))
    override fun close() {
        // onClose enters lock while Java-WebSocket holds its connection monitor.
        // Never take those locks in reverse order when both endpoints close.
        val closing = synchronized(lock) {
            stopped = true
            clear()
            streaming = false
            client.also { client = null }
        }
        closing?.close(1000, "stopped")
        audio.close()
        scope.cancel()
        server.stop(1_000)
    }
}
