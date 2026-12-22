package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun independentConsentAndConversationGuard() {
        val state = mutableStateOf(AppUiState())
        compose.setContent { Column { UpdateSettings(state.value) } }
        val automatic = compose.onNodeWithContentDescription("Проверять автоматически")
        val manual = compose.onNodeWithText("Проверить обновления")
        automatic.assertIsOff()
        manual.performClick()
        compose.onNodeWithText("GitHub увидит ваш IP-адрес", substring = true).assertExists()
        compose.onNodeWithText("Отмена").performClick()
        automatic.assertIsOff().performClick()
        compose.onNodeWithText("Включить").performClick()
        automatic.assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { state.value = AppUiState(paused = true) }
        manual.assertIsNotEnabled()
    }
}
