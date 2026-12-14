package org.localcaptions.ui

import android.Manifest.permission.RECORD_AUDIO
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.NpuPreparation
import org.localcaptions.core.NpuStatus
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val state = mutableStateOf(AppUiState())
    private var started = 0
    private var finished = false
    private var cancelled = false
    private fun status(value: NpuStatus) { state.value = state.value.copy(npu = NpuPreparation(value)) }
    private fun click(label: String) = compose.onNodeWithText(label).performClick()
    private fun chooseSize(initial: NpuStatus) {
        shadowOf(compose.activity.application).grantPermissions(RECORD_AUDIO)
        status(initial)
        compose.setContent { Onboarding(state.value, AppActions(
            onPrepareNpu = { started++; status(NpuStatus.PREPARING) }, onCancelNpu = { cancelled = true },
            onFinishOnboarding = { finished = true })) }
        compose.onNodeWithText("Читайте, что говорят рядом").assertIsDisplayed()
        click("Продолжить")
        compose.onNodeWithText("Доступ к микрофону").assertIsDisplayed()
        assertEquals(0, started)
        click("Разрешить микрофон")
        compose.onNodeWithText("Размер субтитров").assertIsDisplayed()
        assertFalse(finished)
    }
    @Test fun unsupportedGoesStraightToConversation() {
        chooseSize(NpuStatus.UNSUPPORTED)
        click("Начать слушать")
        compose.runOnIdle { assertTrue(finished); assertEquals(0, started) }
    }
    @Test fun preparationCompletedDuringSizeSkipsTimer() {
        chooseSize(NpuStatus.NOT_READY)
        compose.runOnIdle { assertEquals(1, started); status(NpuStatus.READY) }
        click("Начать слушать")
        compose.onNodeWithText("Готово").assertIsDisplayed()
        click("Продолжить")
        compose.runOnIdle { assertTrue(finished) }
    }
    @Test fun laterWaitsForCancellation() {
        chooseSize(NpuStatus.NOT_READY)
        click("Начать слушать")
        compose.onNodeWithText("Готовим распознавание").assertIsDisplayed()
        click("Сделать позже")
        compose.runOnIdle { assertTrue(cancelled); assertFalse(finished); status(NpuStatus.NOT_READY) }
        compose.runOnIdle { assertTrue(finished) }
    }
}
