package org.localcaptions.ui

import androidx.activity.ComponentActivity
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

    @Test fun canSelectFullWhileReceivingGlassesAudio() {
        var selected: SpeakerMode? = null
        compose.setContent {
            SettingsScreen(AppUiState(g2Enabled = true, listening = true, activeMode = SpeakerMode.LITE,
                fullModeAvailable = true), AppActions(onMode = { selected = it })) {}
        }
        compose.onNodeWithText("Все собеседники").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(SpeakerMode.FULL, selected) }
    }

    @Test fun waitingForGlassesOffersEvenInsteadOfStartingPhoneMicrophone() {
        compose.setContent { CaptionsApp(AppUiState(g2Enabled = true), AppActions()) }
        compose.onNodeWithText("Начать").assertDoesNotExist()
        compose.onNodeWithText("Открыть Even").assertIsEnabled()
    }
}
