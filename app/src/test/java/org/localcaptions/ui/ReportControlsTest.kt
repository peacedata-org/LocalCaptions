package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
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
            ReportControls(AppUiState(reportPreviewMinutes = 15,
                reportCounts = mapOf(ReportPart.LOG to 1, ReportPart.CONTACT to 2)), AppActions(onReportRecording = { enabled = it },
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

    @Test fun selectionSurvivesDismissConsentAndRestorationAndPartialShareNeedsConfirmation() {
        var preview = 0
        var selected: Set<ReportPart>? = null
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            ReportControls(AppUiState(reportPreviewMinutes = 15, reportCounts = mapOf(ReportPart.TEXT to 3)),
                AppActions(onReportPreview = { preview = it }, onShareReport = { _, parts -> selected = parts }))
        }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.runOnIdle { assertEquals(60, preview) }
        compose.onNodeWithText("Поделиться ZIP").assertIsNotEnabled()
        compose.onNodeWithText("15 мин").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(15, preview) }
        compose.onNodeWithText("Поделиться ZIP").assertIsNotEnabled()
        compose.onNodeWithText("Доступно фрагментов: 3").assertExists()
        compose.onNodeWithText(ReportPart.TEXT.title).performScrollTo().performClick()
        compose.onNodeWithText("Закрыть").performClick()
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Включить запись звука").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("15 мин").assertIsSelected()
        compose.onNodeWithText(ReportPart.TEXT.title).assertIsOn()
        compose.onNodeWithText("Поделиться ZIP").performClick()
        compose.onNodeWithText(ReportPart.LOG.title, substring = true).assertExists()
        compose.runOnIdle { assertNull(selected) }
        compose.onNodeWithText("Поделиться доступными").performClick()
        compose.runOnIdle { assertEquals(setOf(ReportPart.TEXT), selected) }
    }

    @Test fun backgroundRequiresSeparateOptInAndConfirmation() {
        var requests = 0
        compose.setContent {
            ReportControls(AppUiState(), AppActions(onReportRecording = { fail() }, onReportBackground = { requests++ }))
        }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Включить запись звука").performScrollTo().performClick()
        compose.onNodeWithText("Записывать активный разговор G2 и в фоне").assertIsOff().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithText("Все согласны, включить").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun allCheckboxesReachTheShareActionAfterStartingRecording() {
        var selected: Set<ReportPart>? = null
        val recording = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            ReportControls(AppUiState(reportRecording = recording.value, reportPreviewMinutes = 60,
                reportCounts = ReportPart.entries.associateWith { if (recording.value) 1 else 0 }),
                AppActions(onReportRecording = { recording.value = it },
                    onShareReport = { _, parts -> selected = parts }))
        }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Выбрать всё").performScrollTo().performClick()
        compose.onNodeWithText("Поделиться ZIP").assertIsNotEnabled()
        compose.onNodeWithText("Включить запись звука").performScrollTo().performClick()
        compose.onNodeWithText("Все согласны, включить").performClick()
        compose.onNodeWithText("Отправить отчёт").performClick()
        ReportPart.entries.forEach { compose.onNodeWithText(it.title).assertIsOn() }
        compose.onNodeWithText("Поделиться ZIP").performClick()
        compose.runOnIdle { assertEquals(ReportPart.entries.toSet(), selected) }
    }

    @Test fun ordinaryReportDoesNotIncludeRecordingsOrSubtitlesEvenWhenRecordingIsOn() {
        var selected: Set<ReportPart>? = null
        compose.setContent { ReportControls(AppUiState(reportRecording = true, reportPreviewMinutes = 60,
            reportCounts = ReportPart.entries.associateWith { 1 }),
            AppActions(onShareReport = { _, parts -> selected = parts })) }
        compose.onNodeWithText("Отправить отчёт").performClick()
        compose.onNodeWithText("Поделиться ZIP").performClick()
        compose.runOnIdle { assertEquals(setOf(ReportPart.LOG), selected) }
    }
}
