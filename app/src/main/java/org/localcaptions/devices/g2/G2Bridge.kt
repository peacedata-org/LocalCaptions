package org.localcaptions.devices.g2

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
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
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audio = Channel<ExternalFrame>(10)
    override val frames: Flow<ExternalFrame> = audio.receiveAsFlow()
    @Volatile var onControl: (G2Control) -> Unit = {}
    @Volatile var onConnection: (Boolean) -> Unit = {}
    private var client: WebSocket? = null
    private var snapshot = snapshotJson(CaptionSnapshot(emptyList()))
    private var sequence: Long? = null
    private val server = object : WebSocketServer(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            synchronized(lock) {
                client?.close(1000, "replaced")
                client = conn
                sequence = null
                snapshot = snapshotJson(CaptionSnapshot(emptyList()))
                conn.send(snapshot)
            }
            onConnection(true)
        }
        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            val current = synchronized(lock) {
                if (client !== conn) false else {
                    client = null; sequence = null
                    snapshot = snapshotJson(CaptionSnapshot(emptyList()))
                    true
                }
            }
            if (current) { onControl(G2Control.Stop); onConnection(false) }
        }
        override fun onMessage(conn: WebSocket, message: String) {
            if (synchronized(lock) { client !== conn }) return
            val control = parseControl(message) ?: return conn.close(1003, "invalid control")
            if (control is G2Control.Stop || control is G2Control.Gap || control is G2Control.Start) {
                synchronized(lock) { sequence = null }
            }
            if (control is G2Control.Stop) clear()
            onControl(control)
        }
        override fun onMessage(conn: WebSocket, message: ByteBuffer) {
            if (synchronized(lock) { client !== conn }) return
            val parsed = parseAudio(message) ?: return conn.close(1003, "invalid audio")
            val gap = synchronized(lock) {
                val previous = sequence
                sequence = parsed.sequence
                previous != null && parsed.sequence != ((previous + 1) and 0xffffffffL)
            }
            if (gap) onControl(G2Control.Gap)
            if (audio.trySend(parsed.frame).isFailure) {
                audio.tryReceive()
                audio.trySend(parsed.frame)
                synchronized(lock) { client?.send("{\"type\":\"gap\"}") }
            }
        }
        override fun onError(conn: WebSocket?, ex: Exception) { /* no audio or transcript in logs */ }
        override fun onStart() { connectionLostTimeout = 10 }
    }
    val address: InetSocketAddress get() = server.address
    val port: Int get() = server.port
    fun start() {
        server.start()
        scope.launch {
            while (isActive) {
                delay(3_000)
                synchronized(lock) { client?.send(snapshot) }
            }
        }
    }
    override fun publish(snapshot: CaptionSnapshot) {
        val json = snapshotJson(snapshot)
        synchronized(lock) { this.snapshot = json; client?.send(json) }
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
