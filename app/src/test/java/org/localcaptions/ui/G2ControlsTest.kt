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

    @Test fun chooseModelBetweenConversationsWithoutDisconnectingG2() {
        val current = androidx.compose.runtime.mutableStateOf(AppUiState(preferencesLoaded = true,
            g2Enabled = true, listening = true, models = listOf(
                UiModel("campplus", "CAM", "", "", installed = true),
                UiModel("redimnet2-b3", "B3", "", "", installed = true))))
        compose.setContent { SettingsScreen(current.value, AppActions(onG2 = { error("disconnect") },
            onG2VoiceModel = { model -> current.value = current.value.copy(
                preferences = current.value.preferences.copy(g2VoiceModel = model)) })) {} }
        compose.onNodeWithText("Дополнительные настройки").performScrollTo().performClick()
        val b3 = compose.onNodeWithText("ReDimNet2-B3")
        val cam = compose.onNodeWithText("CAM++")
        cam.performScrollTo().assertIsSelected()
        b3.assertIsNotEnabled()
        compose.runOnIdle { current.value = current.value.copy(listening = false, paused = true) }
        b3.assertIsNotEnabled()
        compose.runOnIdle { current.value = current.value.copy(paused = false, g2Stopped = true) }
        b3.assertIsEnabled().performClick().assertIsSelected()
        cam.assertIsNotSelected().performClick().assertIsSelected()
        compose.runOnIdle { current.value = current.value.copy(busy = true) }
        b3.assertIsNotEnabled()
    }

    @Test fun modelsAndDictationStayCollapsedUntilRequested() {
        var dictation = false
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true,
                npu = org.localcaptions.core.NpuPreparation(org.localcaptions.core.NpuStatus.READY), models = listOf(
                UiModel("campplus", "CAM++", "Профили голосов", "Описание модели", installed = true))),
                AppActions(onDictation = { dictation = it })) {}
        }
        compose.onNodeWithText("Диктовка").assertDoesNotExist()
        compose.onNodeWithText("Нейропроцессор готов").assertDoesNotExist()
        compose.onNodeWithText("Выбор моделей").assertDoesNotExist()
        compose.onNodeWithText("Диагностика").assertDoesNotExist()
        compose.onNodeWithText("Дополнительные настройки").performScrollTo().performClick()
        compose.onNodeWithText("Нейропроцессор готов").assertExists()
        compose.onNodeWithText("Описание модели").assertDoesNotExist()
        compose.onNodeWithText("Модели на телефоне").performScrollTo().performClick()
        compose.onNodeWithText("Описание модели").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Модели на телефоне").performScrollTo().performClick()
        compose.onNodeWithText("Описание модели").assertDoesNotExist()
        compose.onNodeWithText("Диктовка").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(true, dictation) }
    }

    @Test fun calibrationIsAvailableWhileListeningToGlasses() {
        var started = false
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true, listening = true),
                AppActions(onCalibrateWearer = { started = true })) {}
        }
        compose.onNodeWithText("Калибровать голос").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(true, started) }
    }

    @Test fun showReadingPromptOnlyDuringCalibrationRecording() {
        val sample = androidx.compose.runtime.mutableStateOf(UiEnrollment("owner", recording = true,
            isProbe = true, calibrating = true, elapsedSeconds = 2))
        compose.setContent { EnrollmentDialog(sample.value, null, AppActions()) }
        val prompt = org.localcaptions.core.enrollmentPhrases.take(2).joinToString(" ")
        compose.onNodeWithText(prompt).assertIsDisplayed()
        compose.onNodeWithText("2 из 6 секунд", substring = true).assertExists()
        compose.runOnIdle { sample.value = sample.value.copy(recording = false, busy = true) }
        compose.onNodeWithText(prompt).assertDoesNotExist()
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

    @Test fun drawerControlsGlassesAndModesWithoutOpeningSettings() {
        val state = androidx.compose.runtime.mutableStateOf(AppUiState())
        var mode: SpeakerMode? = null
        compose.setContent { CaptionsApp(state.value, AppActions(
            onG2 = { state.value = state.value.copy(g2Enabled = it) }, onMode = { mode = it })) }
        compose.onNodeWithTag("reader-menu").performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(1000)
        val toggle = compose.onNodeWithContentDescription("Очки Even G2")
        toggle.assertIsOff().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        toggle.assertIsOn()
        compose.onNodeWithText("Открыть Even").assertIsDisplayed()
        compose.onNodeWithText("Только мой").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(SpeakerMode.OWNER, mode) }
        toggle.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        toggle.assertIsOff()
        compose.onNodeWithText("История").assertDoesNotExist()
        compose.onNodeWithText("Настройки").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Открыть историю").performScrollTo().assertIsDisplayed()
    }

    @Test fun phoneChoiceCanBeChangedWhilePausedWithoutStartingCapture() {
        val state = androidx.compose.runtime.mutableStateOf(AppUiState(paused = true))
        compose.setContent { CaptionsApp(state.value, AppActions(
            onPhoneBackground = { state.value = state.value.copy(continuePhone = !state.value.continuePhone) },
            onStart = { error("Changing the preference must not resume capture") })) }
        compose.onNodeWithTag("reader-menu").performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(1000)
        val choice = compose.onNodeWithText(CONTINUE_PHONE)
        choice.assertIsDisplayed().assertIsOff().performSemanticsAction(SemanticsActions.OnClick)
        choice.assertIsOn().performSemanticsAction(SemanticsActions.OnClick)
        choice.assertIsOff()
        compose.runOnIdle { state.value = AppUiState(devicePlayback = true) }
        choice.assertDoesNotExist()
        compose.runOnIdle { state.value = AppUiState(g2Enabled = true) }
        choice.assertDoesNotExist()
    }

    @Test fun unboundGlassesOwnerIsNotANewContact() {
        val own = UiCaption("1", org.localcaptions.core.G2Owner.SELF, "Я", "Это говорю я", isSelf = true)
        compose.setContent { CaptionsApp(AppUiState(g2Enabled = true, listening = true, captions = listOf(own)), AppActions()) }
        compose.onNodeWithText("Я").performClick()
        compose.onNodeWithText("Назвать").assertDoesNotExist()
        compose.onNodeWithText("Приглушить").performClick()
        compose.onNodeWithTag("reader-transcript").performTouchInput { click(androidx.compose.ui.geometry.Offset(24f, 24f)) }
        compose.onNodeWithTag("reader-speaker-panel").assertDoesNotExist()
        compose.onNodeWithTag("reader-menu").performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.advanceTimeBy(1000)
        compose.onNodeWithText("Новый голос").assertDoesNotExist()
        compose.onNode(hasText("Я") and hasAnyAncestor(hasTestTag("reader-controls-panel"))).assertHasNoClickAction()
    }

    @Test fun waitingForGlassesOffersEvenInsteadOfStartingPhoneMicrophone() {
        compose.setContent { CaptionsApp(AppUiState(g2Enabled = true), AppActions()) }
        compose.onNodeWithText("Начать").assertDoesNotExist()
        compose.onNodeWithText("Открыть Even").assertIsEnabled()
    }
}
