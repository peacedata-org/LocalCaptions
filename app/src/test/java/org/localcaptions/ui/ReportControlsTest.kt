package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.data.ReportPart
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReportControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun noAudioUntilConsentAndShareOnlySelectedCategories() {
        var enabled = false
        var result: Pair<Int, Set<ReportPart>>? = null
        compose.setContent {
            ReportControls(AppUiState(), AppActions(onReportRecording = { enabled = it },
                onShareReport = { period, parts -> result = period to parts }))
        }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Включить запись звука").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(enabled); assertNull(result) }
        compose.onNodeWithText("Все согласны, включить").performClick()
        compose.runOnIdle { assertTrue(enabled); assertNull(result) }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("15 мин").performScrollTo().performClick()
        compose.onNodeWithText(ReportPart.CONTACT.title).performScrollTo().performClick()
        compose.onNodeWithText("Поделиться ZIP").performClick()
        compose.runOnIdle { assertEquals(15 to setOf(ReportPart.LOG, ReportPart.CONTACT), result) }
    }

    @Test fun ordinaryReportDoesNotIncludeRecordingsOrSubtitlesEvenWhenRecordingIsOn() {
        var selected: Set<ReportPart>? = null
        compose.setContent { ReportControls(AppUiState(reportRecording = true),
            AppActions(onShareReport = { _, parts -> selected = parts })) }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Поделиться ZIP").performClick()
        compose.runOnIdle { assertEquals(setOf(ReportPart.LOG), selected) }
    }
}
