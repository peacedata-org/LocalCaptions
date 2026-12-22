package org.localcaptions

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.SpeakerMode
import org.localcaptions.data.PreferenceRepository
import org.localcaptions.ui.AppActions
import org.localcaptions.ui.PHONE_CHOICE

/** Real foreground lifecycle and microphone ownership. Never stores PCM, text, logs or screenshots. */
@RunWith(AndroidJUnit4::class)
class MainActivityLifecycleTest {
    @Test fun backgroundPausesCaptureAndForegroundRequiresExplicitResume() = exerciseConversation(false)

    @Test fun notifiedConversationSurvivesAppSwitchUntilNotificationPause() = exerciseConversation(true)

    private fun exerciseConversation(notified: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val choices = context.getSharedPreferences(MainActivity::class.java.simpleName, Context.MODE_PRIVATE)
        val source = context.getSharedPreferences("audio-source", Context.MODE_PRIVATE)
        val closed = source.getBoolean("phoneClosed", false)
        val original = choices.all[PHONE_CHOICE] as Boolean?
        try {
            choices.edit().putBoolean(PHONE_CHOICE, false).apply()
            runConversation(context, notified)
        } finally {
            source.edit().putBoolean("phoneClosed", closed).apply()
            val editor = choices.edit()
            if (original == null) editor.remove(PHONE_CHOICE) else editor.putBoolean(PHONE_CHOICE, original)
            editor.apply()
        }
    }

    private fun runConversation(context: Context, notified: Boolean) {
        // Run AudioCaptureDeviceTest first: that test uses the normal Android permission dialog.
        // This lifecycle check does not grant recording permission through shell or hidden APIs.
        assumeTrue("Run after the normal microphone permission test and allow recording in Android",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val manager = context.getSystemService(AudioManager::class.java)
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        if (notified) assumeTrue("Allow conversation notifications first", PhoneCaptionService.prepareChannel(context))
        fun notification() = notifications.activeNotifications.firstOrNull { it.id == 3 }?.notification
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var model: CaptionsViewModel
            lateinit var actions: AppActions
            scenario.onActivity { activity ->
                model = ViewModelProvider(activity)[CaptionsViewModel::class.java]
                actions = model.actions { permitted -> permitted() }
            }
            await("Initial model preparation did not finish", timeoutMs = 90_000) { !model.state.value.busy }
            val originalMode = model.state.value.preferences.speakerMode
            val originalSummarySetting = model.state.value.preferences.saveSummaries
            try {
                scenario.onActivity { actions.onSaveSummaries(false) }
                await("Summary persistence did not turn off for the physical microphone test") {
                    !model.state.value.preferences.saveSummaries
                }
                scenario.onActivity { actions.onStop() }
                await("Previous session did not finish") {
                    !model.state.value.busy && !model.state.value.listening && !model.state.value.paused
                }
                scenario.onActivity { actions.onMode(SpeakerMode.TEXT_ONLY) }
                await("TEXT_ONLY preference was not applied") {
                    !model.state.value.busy && model.state.value.preferences.speakerMode == SpeakerMode.TEXT_ONLY
                }
                scenario.onActivity { actions.onStart() }
                await("Foreground recording did not start") { model.state.value.listening && !model.state.value.busy }
                await("AudioRecord did not become active") { manager.activeRecordingConfigurations.isNotEmpty() }

                val started = checkNotNull(model.state.value.startedAt)
                assertTrue(notification() == null)
                if (notified) scenario.onActivity { model.startPhone(it) }
                if (notified) await("No conversation notification") { notification() != null }
                val initial = notification()
                scenario.moveToState(Lifecycle.State.CREATED)
                if (notified) {
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    assertTrue(model.state.value.listening)
                    assertTrue(manager.activeRecordingConfigurations.isNotEmpty())
                    val n = checkNotNull(initial)
                    assertEquals("Идёт разговор", n.extras.getString(Notification.EXTRA_TITLE))
                    assertEquals(checkNotNull(captions.current).microphone.value, n.extras.getString(Notification.EXTRA_TEXT))
                    assertEquals(started, n.`when`)
                    assertTrue(n.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
                    assertTrue(n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
                    assertEquals(listOf("Пауза", "Закрыть"), n.actions.map { it.title.toString() })
                    assertEquals(checkNotNull(n.deleteIntent), n.actions.last().actionIntent)
                    checkNotNull(n.actions.first().actionIntent).send()
                    await("Paused notification still visible") { notification() == null }
                }
                await("Background failed to pause and release the microphone") {
                    model.state.value.paused && !model.state.value.listening && manager.activeRecordingConfigurations.isEmpty()
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    assertSame("Foreground recreation replaced the retained conversation model", model,
                        ViewModelProvider(activity)[CaptionsViewModel::class.java])
                }
                Thread.sleep(500)
                assertTrue("Foreground must preserve the paused conversation", model.state.value.paused)
                assertFalse("Foreground must not start recording automatically", model.state.value.listening)
                assertTrue(manager.activeRecordingConfigurations.isEmpty())

                scenario.onActivity { actions.onStart() }
                await("Explicit resume did not restart capture") { model.state.value.listening && !model.state.value.paused }
                await("Resumed AudioRecord did not become active") { manager.activeRecordingConfigurations.isNotEmpty() }
                if (notified) {
                    var stale = checkNotNull(initial).deleteIntent
                    for (dismiss in listOf(false, true)) {
                        await("Capture not ready") { model.state.value.listening && !model.state.value.busy }
                        scenario.onActivity { model.startPhone(it) }
                        await("Missing notification") { notification() != null }
                        val n = checkNotNull(notification())
                        assertEquals(if (dismiss) checkNotNull(model.state.value.startedAt) else started, n.`when`)
                        scenario.moveToState(Lifecycle.State.CREATED)
                        checkNotNull(stale).send()
                        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                        assertTrue(model.state.value.phoneBackground)
                        stale = n.deleteIntent
                        checkNotNull(if (dismiss) n.deleteIntent else n.actions.last().actionIntent).send()
                        await("Close did not finish capture") {
                            val state = model.state.value
                            !state.listening && !state.paused && !state.busy && !state.phoneBackground &&
                                state.captions.isEmpty() && manager.activeRecordingConfigurations.isEmpty() && notification() == null
                        }
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        scenario.onActivity { model.autoStart() }
                        assertFalse(model.state.value.busy || model.state.value.listening)
                        if (!dismiss) scenario.onActivity { actions.onStart() }
                    }
                    return@use
                }
                scenario.onActivity { actions.onPause() }
                await("Manual pause did not release capture") {
                    model.state.value.paused && !model.state.value.listening && manager.activeRecordingConfigurations.isEmpty()
                }
                assertNull("Intentional manual pause should not create an error", model.state.value.error)
                scenario.onActivity { actions.onStop() }
                await("Finish did not clear the paused session") {
                    !model.state.value.busy && !model.state.value.paused && !model.state.value.listening &&
                        model.state.value.captions.isEmpty() && manager.activeRecordingConfigurations.isEmpty()
                }
            } finally {
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { actions.onStop() }
                await("Microphone cleanup did not finish") { !model.state.value.busy && !model.state.value.listening }
                runBlocking { PreferenceRepository(context).update { it.copy(speakerMode = originalMode, saveSummaries = originalSummarySetting) } }
            }
        }
    }

    private fun await(message: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
        assertTrue(message, condition())
    }
}
