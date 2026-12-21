package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.BuildConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WhatsNewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun notice() = ReleaseNotice(compose.activity.getSharedPreferences("release-test", 0))

    @Test fun freshInstallSkipsAndLaterUpdateSurvivesRestartUntilRead() {
        assertFalse(notice().pending(6, false))
        assertFalse(notice().pending(6, true))
        assertTrue(notice().pending(8, true))
        assertTrue(notice().pending(8, true))
        notice().acknowledge(8)
        notice().acknowledge(7)
        assertFalse(notice().pending(8, true))
        assertFalse(notice().pending(7, true))
        assertTrue(notice().pending(9, true))
    }

    @Test fun upgradeFromLegacyBuildShowsBundledNotesOnce() {
        val store = notice()
        val code = BuildConfig.VERSION_CODE
        assertTrue(BuildConfig.RELEASE_NOTES.isNotBlank())
        compose.setContent {
            var visible by remember { mutableStateOf(store.pending(code, true)) }
            if (visible) WhatsNew { store.acknowledge(code); visible = false }
        }
        compose.onNodeWithText("Что нового в версии " + BuildConfig.VERSION_NAME).assertIsDisplayed()
        compose.onNodeWithText(BuildConfig.RELEASE_NOTES).assertExists()
        compose.onNodeWithText("Понятно").performClick()
        compose.onNodeWithText("Понятно").assertDoesNotExist()
        assertFalse(notice().pending(code, true))
    }
}
