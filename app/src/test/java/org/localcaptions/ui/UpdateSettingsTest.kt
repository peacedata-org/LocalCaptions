package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.localcaptions.Release
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @org.junit.Before fun resetConsent() {
        val app = compose.activity.application
        app.getSharedPreferences("updates", 0).edit().clear().commit()
        ViewModelProvider(compose.activity, ViewModelProvider.AndroidViewModelFactory(app))[Updates::class.java]
    }

    @Test fun firstIdleAfterConversationOffersDirectAccessOnlyOnce() {
        val updates = ViewModelProvider(compose.activity)[Updates::class.java]
        val states = MutableStateFlow(AppUiState(listening = true))
        val idle = mutableStateOf(false)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        compose.runOnIdle {
            updates.bind(states)
            assertTrue(updates.automatic)
        }
        compose.setContent {
            AutomaticCheck(idle.value, updates) {
                calls.incrementAndGet()
                Release("9.0.0", "- Новые возможности\n\n- Второй пункт", 1234)
            }
            CaptionsApp(states.collectAsState().value, AppActions(), resumed = idle.value)
        }
        compose.mainClock.advanceTimeBy(3000)
        compose.runOnIdle {
            assertEquals(0, calls.get())
            states.value = AppUiState()
            idle.value = true
        }
        compose.mainClock.advanceTimeBy(3000)
        compose.waitUntil(5000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            updates.offer != null
        }
        compose.onNodeWithText("Есть обновление · 9.0.0").assertExists()
        compose.onNodeWithText("Что нового").performClick()
        compose.onNodeWithText("Второй пункт").assertExists()
        compose.onNodeWithText("- Новые возможности").assertDoesNotExist()
        compose.onNode(hasText("Обновить") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        compose.onNodeWithText("Новые возможности").assertExists()
        compose.onNodeWithText("← К чтению").performClick()
        compose.mainClock.advanceTimeBy(3000)
        compose.onNodeWithText("Позже").assertDoesNotExist()
        assertEquals(1, calls.get())
    }

    @Test fun laterAtLargeFontDefersOnlyUntilNextDailyCheck() {
        val updates = ViewModelProvider(compose.activity)[Updates::class.java]
        val prefs = compose.activity.getSharedPreferences("updates", 0)
        val open = mutableStateOf(true)
        val release = Release("9.0.0", (1..25).joinToString("\n") { "- Изменение номер $it" }, 1234)
        compose.runOnIdle { updates.bind(MutableStateFlow(AppUiState())) }
        compose.setContent {
            AutomaticCheck(open.value, updates) { release }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                updates.offer?.let { UpdateOffer(it, updates::postpone) { fail() } }
            }
        }
        fun awaitOffer() {
            compose.mainClock.advanceTimeBy(3000)
            compose.waitUntil(5000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                updates.offer != null
            }
        }
        awaitOffer()
        compose.onNodeWithText("Что нового").performClick()
        compose.onNodeWithText("Изменение номер 25").performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Позже") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(3000)
        compose.onNodeWithText("Что нового").assertDoesNotExist()
        compose.runOnIdle { open.value = false }
        compose.runOnIdle {
            prefs.edit().putLong("last", System.currentTimeMillis() - 86_400_001L).apply()
            open.value = true
        }
        awaitOffer()
        compose.onNodeWithText("Что нового").assertExists()
    }

    @Test fun disablingAutomaticCancelsPendingCheck() {
        val updates = ViewModelProvider(compose.activity)[Updates::class.java]
        val started = java.util.concurrent.CountDownLatch(1)
        val interrupted = java.util.concurrent.CountDownLatch(1)
        compose.runOnIdle {
            updates.bind(MutableStateFlow(AppUiState()))
            updates.allowAutomatic(true)
            updates.checkNow(auto = true) {
                started.countDown()
                try {
                    java.util.concurrent.CountDownLatch(1).await(5, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
                Release("9.0.0", "", 1234)
            }
        }
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        compose.runOnIdle { updates.allowAutomatic(false) }
        assertTrue(interrupted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        compose.runOnIdle { assertNull(updates.offer) }
    }

    @Test fun independentConsentAndConversationGuard() {
        val state = mutableStateOf(AppUiState())
        compose.setContent { Column { UpdateSettings(state.value) } }
        val automatic = compose.onNodeWithContentDescription("Проверять автоматически")
        val manual = compose.onNodeWithText("Проверить обновления")
        automatic.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertFalse(Updates(compose.activity.application).automatic) }
        manual.performClick()
        compose.onNodeWithText("Звук, тексты и контакты не передаются", substring = true).assertExists()
        compose.onNodeWithText("Отмена").performClick()
        automatic.assertIsOff().performClick()
        automatic.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { state.value = AppUiState(paused = true) }
        manual.assertIsNotEnabled()
    }
}
