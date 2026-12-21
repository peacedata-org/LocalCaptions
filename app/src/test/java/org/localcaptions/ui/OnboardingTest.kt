package org.localcaptions.ui

import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.core.app.ActivityOptionsCompat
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
    private val owner = org.localcaptions.core.Contact.self()
    private val restore by lazy { StateRestorationTester(compose) }
    private fun enroll(id: String) {
        state.value = state.value.copy(contacts = listOf(owner), enrollment = UiEnrollment(id, recording = true, usableSeconds = 20))
    }
    private fun chooseSize(initial: NpuStatus) {
        shadowOf(compose.activity.application).grantPermissions(RECORD_AUDIO)
        status(initial)
        restore.setContent { Onboarding(state.value, AppActions(
            onSaveAndEnroll = { enroll(it.id) }, onStartEnrollment = ::enroll,
            onCancelEnrollment = { state.value = state.value.copy(enrollment = null) },
            onFinishEnrollment = { state.value = state.value.copy(enrollment = UiEnrollment(owner.id, busy = true, canSave = true)) },
            onPrepareNpu = { started++; status(NpuStatus.PREPARING) }, onCancelNpu = { cancelled = true },
            onFinishOnboarding = { finished = true })) }
        compose.onNodeWithText("Читайте, что говорят рядом").assertIsDisplayed()
        click("Продолжить")
        compose.onNodeWithText("Доступ к микрофону").assertIsDisplayed()
        assertEquals(0, started)
        click("Продолжить")
        compose.onNodeWithText("Уведомления").assertIsDisplayed()
        click("Только на экране")
        compose.onNodeWithText("Размер субтитров").assertIsDisplayed()
        compose.onNodeWithText("Записать голос").assertDoesNotExist()
        assertFalse(finished)
    }
    @Test fun onlyConfirmedSaveAdvancesAfterRotation() {
        chooseSize(NpuStatus.UNSUPPORTED)
        click("Продолжить")
        click("Записать голос")
        click("Хватит, сохранить")
        compose.runOnIdle { state.value = state.value.copy(profileCounts = mapOf(owner.id to 1)) }
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Ваш голос сохранён").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(finished)
            state.value = state.value.copy(enrollment = UiEnrollment(owner.id, saved = true))
        }
        compose.onNodeWithText("Ваш голос сохранён").assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("✓").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(3000)
        compose.runOnIdle { assertNull(state.value.enrollment); assertTrue(finished) }
    }
    @Test fun savedVoiceStartsDeferredPreparationAfterDialogCloses() {
        chooseSize(NpuStatus.NOT_READY)
        click("Продолжить")
        click("Записать голос")
        click("Хватит, сохранить")
        compose.runOnIdle {
            assertEquals(0, started)
            state.value = state.value.copy(enrollment = UiEnrollment(owner.id, saved = true), profileCounts = mapOf(owner.id to 1))
        }
        compose.onNodeWithText("Ваш голос сохранён").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(3000)
        compose.onNodeWithText("Готовим распознавание").assertIsDisplayed()
        compose.runOnIdle { assertNull(state.value.enrollment); assertEquals(1, started) }
    }
    @Test fun cancelAndFailedSaveKeepEmptyOwnerRetryable() {
        chooseSize(NpuStatus.UNSUPPORTED)
        click("Продолжить")
        click("Записать голос")
        click("Отмена")
        click("Записать голос")
        click("Хватит, сохранить")
        compose.runOnIdle { state.value = state.value.copy(enrollment = UiEnrollment(owner.id, qualityMessage = "Ошибка")) }
        click("Закрыть")
        compose.onNodeWithText("Записать голос").assertIsDisplayed()
        assertFalse(finished)
        click("Пропустить")
        compose.runOnIdle { assertTrue(finished) }
    }
    @Test fun notificationPermissionIsNotConsent() {
        shadowOf(compose.activity.application).grantPermissions(RECORD_AUDIO, POST_NOTIFICATIONS)
        val prefs = compose.activity.getPreferences(Context.MODE_PRIVATE)
        prefs.edit().putBoolean(RECORD_AUDIO, true).putBoolean(POST_NOTIFICATIONS, true).apply()
        compose.setContent { Onboarding(state.value, AppActions()) }
        compose.onNodeWithText("Только на экране").assertIsDisplayed()
        assertFalse(prefs.contains(PHONE_CHOICE))
        click(CONTINUE_PHONE)
        compose.onNodeWithText("Размер субтитров").assertIsDisplayed()
        assertTrue(prefs.getBoolean(PHONE_CHOICE, false))
    }
    @Test fun deniedRequestsStaySequentialAcrossRotation() {
        shadowOf(compose.activity.application).denyPermissions(RECORD_AUDIO, POST_NOTIFICATIONS)
        status(NpuStatus.UNSUPPORTED)
        val requests = mutableListOf<String>()
        var code = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    code = requestCode
                    requests += input as String
                }
            }
        }
        val restore = StateRestorationTester(compose)
        restore.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                Onboarding(state.value, AppActions(onFinishOnboarding = { finished = true }))
            }
        }
        click("Продолжить")
        click("Разрешить микрофон")
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(listOf(RECORD_AUDIO), requests)
            owner.activityResultRegistry.dispatchResult(code, false)
        }
        click(CONTINUE_PHONE)
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(listOf(RECORD_AUDIO, POST_NOTIFICATIONS), requests)
            owner.activityResultRegistry.dispatchResult(code, false)
        }
        assertFalse(compose.activity.getPreferences(Context.MODE_PRIVATE).getBoolean(PHONE_CHOICE, true))
        compose.onNodeWithText("Размер субтитров").assertIsDisplayed()
        click("Продолжить")
        compose.runOnIdle { assertTrue(finished) }
    }
    @Test fun skippingBothSurvivesReopeningBeforeSetupCompletes() {
        shadowOf(compose.activity.application).denyPermissions(RECORD_AUDIO, POST_NOTIFICATIONS)
        status(NpuStatus.UNSUPPORTED)
        val visible = mutableStateOf(true)
        compose.setContent { if (visible.value) Onboarding(state.value, AppActions(onFinishOnboarding = { finished = true })) }
        click("Продолжить")
        click("Не сейчас")
        compose.onNodeWithText(CONTINUE_PHONE).assertIsDisplayed()
        click("Только на экране")
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithText("Размер субтитров").assertIsDisplayed()
        compose.onNodeWithText("Начать слушать").assertDoesNotExist()
        assertFalse(compose.activity.getPreferences(Context.MODE_PRIVATE).getBoolean(POST_NOTIFICATIONS, true))
        click("Продолжить")
        compose.runOnIdle { assertTrue(finished) }
    }
    @Test fun unsupportedGoesStraightToConversation() {
        chooseSize(NpuStatus.UNSUPPORTED)
        click("Продолжить")
        compose.onNodeWithText("Мой голос").assertIsDisplayed()
        click("Пропустить")
        compose.runOnIdle { assertTrue(finished); assertEquals(0, started) }
    }
    @Test fun preparationCompletedDuringSizeSkipsTimer() {
        state.value = state.value.copy(contacts = listOf(owner), profileCounts = mapOf(owner.id to 1))
        chooseSize(NpuStatus.NOT_READY)
        compose.runOnIdle { assertEquals(1, started); status(NpuStatus.READY) }
        click("Продолжить")
        compose.onNodeWithText("Готово").assertIsDisplayed()
        click("Продолжить")
        compose.runOnIdle { assertTrue(finished) }
    }
    @Test fun laterWaitsForCancellation() {
        chooseSize(NpuStatus.NOT_READY)
        click("Продолжить")
        click("Пропустить")
        compose.onNodeWithText("Готовим распознавание").assertIsDisplayed()
        click("Сделать позже")
        compose.runOnIdle { assertTrue(cancelled); assertFalse(finished); status(NpuStatus.NOT_READY) }
        compose.runOnIdle { assertTrue(finished) }
    }
}
