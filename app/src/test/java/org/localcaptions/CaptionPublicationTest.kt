package org.localcaptions

import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.robolectric.shadows.ShadowSystemClock
import java.net.URI
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.audio.CaptionPipeline
import org.localcaptions.core.Caption
import org.localcaptions.core.CaptionSink
import org.localcaptions.core.CaptionSnapshot
import org.localcaptions.devices.g2.G2Bridge
import org.localcaptions.devices.g2.G2Control
import org.localcaptions.ml.ModelRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Robolectric has no thermal service, and the runtime subscribes to it on creation. */
@Implements(PowerManager::class)
class NoThermalService {
    @Implementation protected fun addThermalStatusListener(executor: Executor, listener: PowerManager.OnThermalStatusChangedListener) = Unit
    @Implementation protected fun removeThermalStatusListener(listener: PowerManager.OnThermalStatusChangedListener) = Unit
}

/** The real runtime, G2 session and plugin controls; only the recognized text is supplied by the test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [NoThermalService::class])
class CaptionPublicationTest {
    private lateinit var runtime: CaptionRuntime
    private lateinit var session: CaptionRuntime.G2Session
    private lateinit var pipeline: CaptionPipeline
    private val glasses = CopyOnWriteArrayList<CaptionSnapshot>()
    private val sink = object : CaptionSink {
        override fun publish(snapshot: CaptionSnapshot) { glasses.add(snapshot) }
    }
    private val state get() = runtime.state.value
    private val shown get() = state.captions.map { it.text }
    private val onGlasses get() = glasses.lastOrNull()?.captions.orEmpty().map { it.text }

    @Before fun connectGlasses() {
        val app = RuntimeEnvironment.getApplication()
        // Sparse files of the declared sizes: the models count as installed and nothing is copied or loaded.
        ModelRepository(app).let { repository -> repository.models.forEach { model ->
            val directory = repository.directory(model.id).apply { mkdirs() }
            model.artifacts.forEach { artifact ->
                RandomAccessFile(File(directory, artifact.path.substringAfterLast('/')), "rw").use { it.setLength(artifact.size) }
            }
            File(directory, ".verified").writeText(model.version)
        } }
        runtime = CaptionRuntime(app)
        pipeline = CaptionRuntime::class.java.getDeclaredField("pipeline").apply { isAccessible = true }.get(runtime) as CaptionPipeline
        await { state.preferencesLoaded && !state.busy }
        session = runtime.G2Session(G2Bridge(0))
        val startup = session.start(restarted = false) {}
        await { startup.isCompleted }
        assertFalse(startup.isCancelled)
        assertTrue(state.g2Enabled)
        listen()
    }

    @After fun disconnect() {
        runtime.beforePublication = {}
        // Closing only the socket leaves the session's audio watchdog and battery
        // timer on the main looper of the next Robolectric test.
        try {
            val finished = CountDownLatch(1)
            session.finish(disable = false) { finished.countDown() }
            await { finished.count == 0L }
        } finally {
            runtime.close()
        }
    }

    private inline fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) {
                "Timed out: ready=${state.preferencesLoaded} busy=${state.busy} listening=${state.listening} " +
                    "paused=${state.paused} conversation=${state.conversation} rows=${shown.size}"
            }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun listen() {
        session.output = sink
        runBlocking { session.pause(false) }
        assertTrue(state.listening)
    }

    private fun plugin(): WebSocketClient {
        assertTrue(session.device.ready.await(5, TimeUnit.SECONDS))
        val opened = CountDownLatch(1)
        return object : WebSocketClient(URI("ws://127.0.0.1:${session.device.port}")) {
            override fun onOpen(handshake: ServerHandshake) {}
            override fun onMessage(message: String) { opened.countDown() }
            override fun onClose(code: Int, reason: String, remote: Boolean) {}
            override fun onError(ex: Exception) {}
        }.apply {
            assertTrue(connectBlocking(5, TimeUnit.SECONDS))
            assertTrue(opened.await(5, TimeUnit.SECONDS))
        }
    }

    private fun WebSocketClient.startPlugin(beforeDispatch: () -> Unit = {}) {
        val previous = session.output
        val queued = CountDownLatch(1)
        val handle = session.device.onControl
        session.device.onControl = { handle(it); queued.countDown() }
        send("""{"type":"start","mode":"conversation"}""")
        assertTrue(queued.await(5, TimeUnit.SECONDS))
        session.device.onControl = handle
        beforeDispatch()
        await { session.output != null && session.output !== previous }
    }

    private fun disconnectPlugin() {
        val old = plugin()
        old.startPlugin()
        old.closeBlocking()
        await { session.device.diagnostics() == null }
    }

    private fun reconnect(afterMs: Long): WebSocketClient {
        disconnectPlugin()
        ShadowSystemClock.advanceBy(Duration.ofMillis(afterMs))
        return plugin()
    }

    private fun pauseWhileDisconnected() {
        disconnectPlugin()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(35))
        assertTrue(state.listening)
        runtime.actions {}.onPause()
        await { state.paused }
    }

    @Test fun recentPauseWhileDisconnectedSurvivesReconnect() {
        pauseWhileDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        plugin().startPlugin()
        assertTrue(state.paused && !state.listening && session.input.paused)
    }

    @Test fun longAbsenceAfterPauseWhileDisconnectedResumesCaptions() {
        pauseWhileDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMillis(30_001))
        plugin().startPlugin()
        assertTrue(state.listening && !state.paused && !session.input.paused)
    }

    @Test fun longAbsenceResumesPausedCaptions() {
        runtime.actions {}.onPause()
        await { state.paused }
        reconnect(30_001).startPlugin()
        assertTrue(state.listening)
        assertFalse(state.paused)
        assertFalse(session.input.paused)
    }

    @Test fun shortBreakReplacementAndRepeatedStartKeepPause() {
        runtime.actions {}.onPause()
        await { state.paused }
        val second = reconnect(30_000)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60)) // Waiting for Start is not absence.
        second.startPlugin()
        assertTrue(state.paused && !state.listening)
        val replacement = plugin()
        replacement.startPlugin()
        replacement.startPlugin()
        assertTrue(state.paused && !state.listening)
    }

    @Test fun pauseRequestedWhileStartIsQueuedWins() {
        val next = reconnect(60_000)
        next.startPlugin { runtime.actions {}.onPause() }
        assertTrue(state.paused && !state.listening)
        next.startPlugin()
        assertTrue(state.paused && !state.listening)
    }

    @Test fun staleStartCannotResumeAfterSocketReplacement() {
        runtime.actions {}.onPause()
        await { state.paused }
        val next = reconnect(60_000)
        val handle = session.device.onControl
        val queued = CountDownLatch(1)
        session.device.onControl = { handle(it); queued.countDown() }
        next.send("""{"type":"start","mode":"conversation"}""")
        assertTrue(queued.await(5, TimeUnit.SECONDS))
        session.device.onControl = handle
        plugin().startPlugin()
        assertTrue(state.paused && !state.listening)
    }

    @Test fun longBreakDoesNotRestartEndedConversation() {
        runBlocking { session.endConversation() }
        reconnect(60_000).startPlugin()
        assertTrue(state.g2Stopped && !state.listening && !state.paused)
    }

    @Test fun activeConversationContinuesAcrossLongBreak() {
        val id = state.conversation
        reconnect(60_000).startPlugin()
        assertTrue(state.listening && !state.paused)
        assertEquals(id, state.conversation)
    }

    private fun recognize(id: String, text: String) {
        pipeline.store.upsert(Caption(id, id.toLong() * 2_000, id.toLong() * 2_000 + 1_000, text, isFinal = true))
        pipeline.onChanged()
    }

    private fun pauseAndStopFromPlugin() {
        val conversation = state.conversation
        runtime.actions {}.onPause()
        await { state.paused }
        session.device.onControl(G2Control.Stop)
        await { state.conversation > conversation }
    }

    @Test fun captionsComputedBeforeStopNeverReachTheNextConversation() {
        recognize("1", "Старый адрес.")
        await { shown == listOf("Старый адрес.") }

        val computed = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.beforePublication = {
            computed.countDown()
            assertTrue("Timed out waiting for the new conversation", release.await(10, TimeUnit.SECONDS))
        }
        recognize("2", "Старый номер.")
        assertTrue(computed.await(10, TimeUnit.SECONDS))
        runtime.beforePublication = {}

        pauseAndStopFromPlugin()
        // The plugin is opened again before the old computation gets to publish.
        listen()
        val next = state.conversation
        glasses.clear()
        release.countDown()
        synchronized(runtime) {} // Publication holds this monitor until it returns.

        assertEquals(next, state.conversation)
        assertEquals(emptyList<String>(), shown)
        assertTrue(glasses.isEmpty())

        recognize("3", "Новый разговор.")
        await { shown == listOf("Новый разговор.") }
        assertEquals(listOf("Новый разговор."), onGlasses)
    }

    @Test fun ordinaryUpdatesAndStopFromPauseStillWork() {
        recognize("1", "Первая.")
        await { shown == listOf("Первая.") }
        recognize("2", "Вторая.")
        await { shown == listOf("Первая.", "Вторая.") }
        assertEquals(listOf("Первая.", "Вторая."), onGlasses)

        val conversation = state.conversation
        pauseAndStopFromPlugin()
        assertEquals(conversation + 1, state.conversation)
        assertEquals(emptyList<String>(), shown)

        listen()
        recognize("3", "Третья.")
        await { shown == listOf("Третья.") }
        assertEquals(listOf("Третья."), onGlasses)
    }
}
