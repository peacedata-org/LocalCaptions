package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.SpeakerMode
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class G2ControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun calibrationIsAvailableWhileListeningToGlasses() {
        var started = false
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true, listening = true),
                AppActions(onCalibrateWearer = { started = true })) {}
        }
        compose.onNodeWithText("Калибровать голос").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, started) }
    }

    @Test fun phoneAloneDoesNotOfferGlassesCalibration() {
        compose.setContent { SettingsScreen(AppUiState(), AppActions()) {} }
        compose.onNodeWithText("Калибровать голос").assertDoesNotExist()
    }

    @Test fun canSelectOnlyMyVoiceWithoutFullOrEnrollingOnThePhone() {
        var selected: SpeakerMode? = null
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true, listening = true, activeMode = SpeakerMode.LITE,
                fullModeAvailable = false), AppActions(onMode = { selected = it })) {}
        }
        compose.onNodeWithText("Только мой").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(SpeakerMode.OWNER, selected) }
    }

    @Test fun canSelectFullWhileReceivingGlassesAudio() {
        var selected: SpeakerMode? = null
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true, listening = true, activeMode = SpeakerMode.LITE,
                fullModeAvailable = true), AppActions(onMode = { selected = it })) {}
        }
        compose.onNodeWithText("Все собеседники").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(SpeakerMode.FULL, selected) }
    }

    @Test fun pauseAndResumeWithGlassesDoNotToggleTheDevice() {
        var paused = false
        var resumed = false
        val state = androidx.compose.runtime.mutableStateOf(AppUiState(g2Enabled = true, listening = true))
        compose.setContent { CaptionsApp(state.value, AppActions(onG2 = { error("disconnect") },
            onPause = { paused = true }, onStart = { resumed = true })) }
        compose.onNodeWithTag("reader-menu").performClick()
        compose.onNodeWithText("Пауза").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(true, paused)
            state.value = state.value.copy(listening = false, paused = true)
        }
        compose.onNodeWithTag("reader-menu").performClick()
        compose.onNodeWithText("Продолжить").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(true, resumed) }
    }

    @Test fun endingAndStartingAnotherConversationDoNotRequireReconnecting() {
        val state = androidx.compose.runtime.mutableStateOf(AppUiState(g2Enabled = true, listening = true))
        var starts = 0
        compose.setContent { CaptionsApp(state.value, AppActions(onG2 = { error("disconnect") },
            onStop = { state.value = state.value.copy(listening = false, g2Stopped = true) },
            onStart = { starts++ })) }
        compose.onNodeWithTag("reader-menu").performClick()
        compose.onNodeWithText("Завершить").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("reader-menu").performClick()
        compose.onNodeWithText("Начать").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun waitingForGlassesOffersEvenInsteadOfStartingPhoneMicrophone() {
        compose.setContent { CaptionsApp(AppUiState(g2Enabled = true), AppActions()) }
        compose.onNodeWithText("Начать").assertDoesNotExist()
        compose.onNodeWithText("Открыть Even").assertIsEnabled()
    }
}
