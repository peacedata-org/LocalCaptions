package org.localcaptions

import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.audio.CaptionPipeline
import org.localcaptions.core.Caption
import org.localcaptions.core.CaptionSink
import org.localcaptions.core.CaptionSnapshot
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
        session = runtime.G2Session()
        session.start(restarted = false) {}
        await { state.g2Enabled }
        listen()
    }

    @After fun disconnect() {
        runtime.beforePublication = {}
        session.device.close()
        runtime.close()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out: $state" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun listen() {
        session.output = sink
        runBlocking { session.pause(false) }
        assertTrue(state.listening)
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
