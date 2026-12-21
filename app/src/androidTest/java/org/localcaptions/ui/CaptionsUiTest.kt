package org.localcaptions.ui

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.localcaptions.core.AppPreferences
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.ConversationSummary
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode
import java.time.Instant

/** Device tests target accessibility and consent boundaries, independently of ML assets. */
class CaptionsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun modelPreparationGivesWayToReaderWhenCaptureIsReady() {
        var state by mutableStateOf(AppUiState(loading = org.localcaptions.audio.LoadStage.SPEECH))
        compose.setContent { CaptionsApp(state, AppActions()) }
        compose.onNodeWithContentDescription("Пара слов, загрузка").assertIsDisplayed()
        compose.onNodeWithTag("reader-menu").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(loading = null, listening = true) }
        compose.onNodeWithContentDescription("Пара слов, загрузка").assertDoesNotExist()
        compose.onNodeWithTag("reader-menu").assertIsDisplayed()
        compose.onNodeWithText("Слушаю…").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(listening = false, paused = true, loading = org.localcaptions.audio.LoadStage.CAPTURE) }
        compose.onNodeWithContentDescription("Пара слов, загрузка").assertIsDisplayed()
        compose.onNodeWithTag("reader-menu").assertDoesNotExist()
    }

    @Test fun largestTextAtDoubleSystemScaleRemainsScrollableAcrossThemes() {
        var state by mutableStateOf(AppUiState(listening = true, preferences = AppPreferences(textSizeSp = 42, theme = ThemeMode.LIGHT),
            captions = listOf(UiCaption(id = "one", speakerId = "speaker-one", text = "Встречаемся сегодня после обеда."))))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                CaptionsApp(state, AppActions(onTheme = { state = state.copy(preferences = state.preferences.copy(theme = it)) }))
            }
        }
        capturePublicFixture("large-font-light-before-caption-assert.png")
        compose.onNodeWithText("Встречаемся сегодня после обеда.").assertIsDisplayed()
        openDrawer()
        val mic = compose.onNodeWithText("Микрофон", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val input = compose.onNodeWithText(state.actualInput, useUnmergedTree = true)
        assertTrue(input.getUnclippedBoundsInRoot().top >= mic.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText("Тема").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(ThemeMode.DARK, state.preferences.theme) }
        compose.onNodeWithText("Тёмная").assertIsDisplayed()
        compose.onNodeWithContentDescription("К тексту").performClick()
        capturePublicFixture("large-font-dark-before-caption-assert.png")
        compose.onNodeWithText("Встречаемся сегодня после обеда.").assertIsDisplayed()
    }

    @Test fun mutingAChipShrinksOnlyThatVoiceWithoutRemovingText() {
        val captions = listOf(UiCaption("a", "one", "Лис", "Тихая речь."), UiCaption("b", "two", "Сова", "Обычная речь."))
        var state by mutableStateOf(AppUiState(captions = captions))
        compose.setContent { CaptionsApp(state, AppActions(onMuteVoice = { state = state.copy(mutedVoices = setOf(it)) })) }
        compose.onNodeWithText("Лис").performClick()
        compose.onNodeWithText("Приглушить").performClick()
        val annotated = compose.onNodeWithTag("reader-transcript").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single()
        assertTrue(annotated.text.contains("Тихая речь."))
        assertEquals(state.preferences.textSizeSp * .8f, annotated.spanStyles.first().item.fontSize.value, .01f)
        assertNotEquals(annotated.spanStyles.first().item.color, annotated.spanStyles.last().item.color)
        compose.onNodeWithText("Лис").performClick()
        compose.onNodeWithText("Вернуть").assertIsDisplayed()
    }

    @Test fun ownerEntryRecordsWithoutHidingByDefault() {
        var owner: Contact? = null
        compose.setContent { CaptionsApp(AppUiState(), AppActions(onSaveAndEnroll = { owner = it })) }
        openDrawer(); compose.onNodeWithText("Контакты").performScrollTo().performClick()
        compose.onNodeWithText("Мой голос").performClick()
        compose.runOnIdle { assertTrue(owner?.isSelf == true); assertEquals(ContactType.NORMAL, owner?.type) }
    }
    @Test fun duplicateNameOffersExistingVoiceInsteadOfAnotherContact() {
        val nina = Contact(name="Нина"); var enrolled: Contact? = null
        compose.setContent { CaptionsApp(AppUiState(contacts=listOf(nina)), AppActions(onSaveAndEnroll={ enrolled=it })) }
        openDrawer(); compose.onNodeWithText("Контакты").performScrollTo().performClick()
        compose.onNodeWithText("+ Добавить контакт").performClick()
        compose.onNodeWithText("Имя или обозначение").performTextInput(" нина ")
        compose.onNodeWithText("Сохранить контакт").assertIsNotEnabled()
        compose.onNodeWithText("Добавить голос к контакту «Нина»").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(nina.id,enrolled?.id) }
    }
    @Test fun existingContactStartsEnrollmentDirectly() {
        val contact = Contact(name = "Ирина")
        var enrolled: String? = null
        compose.setContent { CaptionsApp(AppUiState(contacts = listOf(contact)), AppActions(onStartEnrollment = { enrolled = it })) }
        openDrawer()
        compose.onNodeWithText("Контакты").performScrollTo().performClick()
        compose.onNodeWithText("Записать голос").performScrollTo().performClick()
        compose.onNodeWithText("Начать запись").assertDoesNotExist()
        compose.runOnIdle { assertEquals(contact.id, enrolled) }
    }

    @Test fun newContactCanGoDirectlyFromNameToRecording() {
        var name: String? = null
        compose.setContent { CaptionsApp(AppUiState(), AppActions(onSaveAndEnroll = { name = it.name })) }
        openDrawer(); compose.onNodeWithText("Контакты").performScrollTo().performClick()
        compose.onNodeWithText("+ Добавить контакт").performClick()
        compose.onNodeWithText("Записать голос").assertIsNotEnabled()
        compose.onNodeWithText("Имя или обозначение").performTextInput("Нина")
        compose.onNodeWithText("Записать голос").performClick()
        compose.runOnIdle { assertEquals("Нина", name) }
    }

    @Test fun guidedRecorderRetriesAndAdvancesAtDoubleFontScale() {
        val phrases = org.localcaptions.core.enrollmentPhrases
        val contact = Contact(name = "Ирина")
        class FakeRecorder {
            var step by mutableStateOf(UiEnrollment(contact.id, recording = true))
            fun speech() { step = if (step.phraseIndex == phrases.lastIndex)
                step.copy(recording = false, saved = true, qualityMessage = "Голос запомнен")
                else step.copy(phraseIndex = step.phraseIndex + 1) }
        }
        val recorder = FakeRecorder()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                EnrollmentDialog(recorder.step, contact, AppActions(onRetryPhrase = { recorder.step = recorder.step.copy(retry = false) }))
            }
        }
        compose.runOnIdle { recorder.step = recorder.step.copy(retry = true) }
        compose.onNodeWithText("Ещё раз").performScrollTo().performClick()
        compose.onNodeWithText("Ещё раз").assertDoesNotExist()
        for (phrase in phrases) {
            compose.onNodeWithText(phrase).performScrollTo().assertIsDisplayed()
            compose.runOnIdle { recorder.speech() }
        }
        compose.onNodeWithText("Голос запомнен").performScrollTo().assertIsDisplayed()
    }

    @Test fun aVoiceProbeCannotSaveOrModifyTheProfile() {
        compose.setContent {
            CaptionsApp(AppUiState(enrollment = UiEnrollment(contactId = "test", isProbe = true,
                elapsedSeconds = 6, qualityMessage = "Голос совпадает с профилем")), AppActions())
        }
        compose.onNodeWithText("Проверка голоса новой фразой").assertIsDisplayed()
        compose.onNodeWithText("Голос совпадает с профилем").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Сохранить голосовой профиль").assertDoesNotExist()
        compose.onNodeWithText("Перезаписать образец").assertDoesNotExist()
        compose.onNodeWithText("Готово").performScrollTo().assertIsDisplayed()
    }

    @Test fun pausedConversationOffersSeparateResumeAndFinishActions() {
        var resumed = 0
        var finished = 0
        compose.setContent {
            CaptionsApp(AppUiState(paused = true, status = "Разговор приостановлен"),
                AppActions(onStart = { resumed++ }, onStop = { finished++ }))
        }
        openDrawer()
        compose.onNodeWithText("Продолжить").performClick()
        compose.runOnIdle { assertEquals(1, resumed); assertEquals(0, finished) }
        openDrawer()
        compose.onNodeWithText("Завершить").performClick()
        compose.runOnIdle { assertEquals(1, finished) }
    }

    @Test fun highlightCyclesWithoutSwitchingRecognitionMode() {
        var selected: SpeakerMode? = null
        compose.setContent {
            CaptionsApp(AppUiState(fullModeAvailable = true), AppActions(onMode = { selected = it }))
        }
        openDrawer()
        compose.onNodeWithText("Подсветка").performScrollTo().performClick()
        compose.onNodeWithText("Знакомые").assertIsDisplayed()
        compose.runOnIdle { assertEquals(null, selected) }
        compose.onNodeWithText("Настройки").performScrollTo().performClick()
        compose.onNodeWithText("Все собеседники").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SpeakerMode.FULL, selected) }
    }

    @Test fun readerHasOnlySpeakersAndTextUntilTheUserRequestsControls() {
        compose.setContent {
            CaptionsApp(AppUiState(listening = true, captions = listOf(
                UiCaption("one", "speaker-one", "Рыжий лис", "Спокойно читаем разговор.", isFinal = false, timeLabel = "12:34"))), AppActions())
        }
        compose.onNodeWithText("Спокойно читаем разговор.").assertIsDisplayed()
        compose.onNodeWithText("Рыжий лис").assertIsDisplayed()
        listOf("Пара слов", "Настройки", "Контакты", "История", "A+", "Знакомые голоса", "Остановить разговор", "12:34", "Речь продолжается…", "К новым репликам").forEach {
            compose.onNodeWithText(it).assertIsNotDisplayed()
        }
        openDrawer()
        compose.onNodeWithTag("reader-controls-panel").assertIsDisplayed()
        compose.onNodeWithContentDescription("К тексту").performClick()
        compose.onNodeWithTag("reader-controls-panel").assertIsNotDisplayed()
        compose.onNodeWithText("Спокойно читаем разговор.").assertIsDisplayed()
    }

    @Test fun sequentialSpeakerMetadataShowsAnUnsplitTextWithoutBindingOrContactNames() {
        val label = "Смена голоса: Рыжий лис, Тихая сова"
        var bindingCalls = 0
        compose.setContent {
            CaptionsApp(AppUiState(listening = true, contacts = listOf(Contact(name = "Личное имя", type = ContactType.EXCLUDED)),
                captions = listOf(UiCaption(id = "change", text = "Как дела? Всё хорошо.", speakerName = label,
                    uncertain = true))), AppActions(onBindSpeaker = { _, _ -> bindingCalls++ }))
        }
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.onNodeWithText("Как дела? Всё хорошо.").assertIsDisplayed()
        compose.onNodeWithText("Голос не определён").assertDoesNotExist()
        compose.onNodeWithText("Личное имя").assertDoesNotExist()
        compose.onNodeWithText("Как дела? Всё хорошо.").performTouchInput { click(center) }
        compose.onNodeWithTag("reader-speaker-panel").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, bindingCalls) }
    }

    @Test fun uncertainSingleSpeakerStillHidesTheUnconfirmedContactName() {
        compose.setContent {
            CaptionsApp(AppUiState(listening = true, captions = listOf(
                UiCaption("uncertain", "slot-one", "Личное имя", "Неуверенная привязка остаётся видимой.", uncertain = true))), AppActions())
        }
        compose.onNodeWithText("Голос не определён").assertDoesNotExist()
        compose.onNodeWithText("Личное имя").assertDoesNotExist()
        compose.onNodeWithText("Неуверенная привязка остаётся видимой.").assertIsDisplayed()
    }

    @Test fun speakerPanelIsBoundedAndLiveTextKeepsUpdating() {
        var state by mutableStateOf(AppUiState(listening = true, contacts = List(12) { Contact(id = "contact-$it", name = "Контакт $it") },
            captions = listOf(UiCaption("one", "speaker-one", "Рыжий лис", "Первая реплика разговора."))))
        compose.setContent { CaptionsApp(state, AppActions()) }
        compose.onNodeWithText("Рыжий лис").performClick()
        compose.onNodeWithText("Назвать").performClick()
        compose.onNodeWithTag("reader-controls-panel").assertIsNotDisplayed()
        compose.onNodeWithTag("reader-speaker-panel").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(captions = listOf(state.captions.single().copy(text = "Новая реплика продолжает появляться."))) }
        compose.onNodeWithText("Новая реплика продолжает появляться.").assertExists()
        capturePublicFixture("reader-speaker-panel-live-update.png")
        compose.onNodeWithText("Новый контакт").performTextInput("Друг")
        compose.onNodeWithText("Создать").performClick()
        compose.onNodeWithTag("reader-speaker-panel").assertDoesNotExist()
    }

    @Test fun touchLockRequiresAnUninterruptedHold() {
        compose.setContent { CaptionsApp(AppUiState(), AppActions()) }
        compose.onNodeWithContentDescription("Заблокировать касания").performTouchInput { click() }
        val unlock = compose.onNodeWithContentDescription("Разблокировать касания")
        unlock.performTouchInput { down(center); advanceEventTime(350); up() }
        unlock.assertIsDisplayed()
        compose.onNodeWithText("Удерживайте, чтобы разблокировать").assertExists()
        unlock.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(2100)
        compose.onRoot().performTouchInput { up() }
        compose.onNodeWithContentDescription("Заблокировать касания").assertIsDisplayed()
    }

    @Test fun latestReturnsToBottomAndFollowsNewText() {
        val captions = List(80) { UiCaption("line-$it", text = "Длинная тестовая реплика номер $it.") }
        var state by mutableStateOf(AppUiState(listening = true, captions = captions))
        compose.setContent { CaptionsApp(state, AppActions()) }
        val reader = compose.onNodeWithTag("reader-transcript")
        val latest = compose.onNodeWithContentDescription("К новым репликам")
        reader.performTouchInput { swipeDown() }
        latest.assertIsDisplayed().performClick()
        latest.assertDoesNotExist()
        compose.runOnIdle { state = state.copy(captions = captions + UiCaption("new", text = "Ещё одна реплика. ".repeat(80))) }
        val scroll = reader.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
        compose.runOnIdle { assertEquals(scroll.maxValue(), scroll.value(), 1f) }
    }

    @Test fun scrollingTheReaderDoesNotOpenControls() {
        compose.setContent {
            CaptionsApp(AppUiState(listening = true, captions = List(24) { UiCaption("line-$it", "speaker-one", "Рыжий лис", "Общедоступная тестовая реплика номер $it.") }), AppActions())
        }
        compose.onNodeWithTag("reader-transcript").performTouchInput { swipeDown() }
        compose.onNodeWithTag("reader-controls-panel").assertIsNotDisplayed()
        compose.onNodeWithTag("reader-speaker-panel").assertDoesNotExist()
    }

    @Test fun readerControlsAreAvailableThroughTalkBackCustomAction() {
        compose.setContent { CaptionsApp(AppUiState(listening = true), AppActions()) }
        val actions = compose.onNodeWithTag("caption-reader").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            val action = actions.single { it.label == "Открыть управление разговором" }
            assertTrue(action.action())
        }
        compose.onNodeWithTag("reader-controls-panel").assertIsDisplayed()
    }

    @Test fun endingTheSessionRemainsAvailableWhileTheEngineIsBusy() {
        var ended = 0
        var paused = 0
        compose.setContent { CaptionsApp(AppUiState(listening = true, busy = true), AppActions(onStop = { ended++ }, onPause = { paused++ })) }
        openDrawer()
        compose.onNodeWithText("Пауза").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, paused) }
        openDrawer()
        compose.onNodeWithText("Завершить").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, ended) }
    }

    @Test fun historyShowsSavedLocalDatesAndRequiresConfirmationForDeletion() {
        val summary = summaryFixture("fixture")
        var deleted: String? = null
        compose.setContent { CaptionsApp(AppUiState(summaries = listOf(summary)), AppActions(onDeleteSummary = { deleted = it })) }
        openHistory()
        compose.onNodeWithText("8 декабря 2026").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("18:10 – 18:15").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ключевые реплики").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("summary-open-fixture").performScrollTo().performClick()
        compose.onNodeWithTag("summary-detail").assertExists()
        compose.onNodeWithText("Удалить итог").performScrollTo().performClick()
        compose.runOnIdle { assertNull(deleted) }
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertNull(deleted) }
        compose.onNodeWithText("Удалить итог").performScrollTo().performClick()
        compose.onNodeWithText("Удалить").performClick()
        compose.runOnIdle { assertEquals(summary.id, deleted) }
    }

    @Test fun clearingHistoryIsConfirmedAndSavingCanBeDisabledSeparately() {
        var clearCalls = 0
        var save: Boolean? = null
        compose.setContent {
            CaptionsApp(AppUiState(summaries = listOf(summaryFixture("fixture"))),
                AppActions(onDeleteAllSummaries = { clearCalls++ }, onSaveSummaries = { save = it }))
        }
        openHistory()
        compose.onNodeWithContentDescription("Сохранять разговоры").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(false, save); assertEquals(0, clearCalls) }
        compose.onNodeWithText("Очистить историю").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertEquals(0, clearCalls) }
        compose.onNodeWithText("Очистить историю").performScrollTo().performClick()
        compose.onNodeWithText("Удалить все").performClick()
        compose.runOnIdle { assertEquals(1, clearCalls) }
    }

    @Test fun historyOpensOnDemandAndReturnsToTheContinuingReader() {
        var state by mutableStateOf(AppUiState(listening = true, summaries = listOf(summaryFixture("fixture")),
            captions = listOf(UiCaption("one", "speaker-one", "Рыжий лис", "Текущий разговор продолжается."))))
        compose.setContent { CaptionsApp(state, AppActions()) }
        compose.onNodeWithText("История разговоров").assertDoesNotExist()
        openHistory()
        compose.onNodeWithText("История разговоров").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(captions = listOf(state.captions.single().copy(text = "Новые слова поступили во время просмотра истории."))) }
        compose.onNodeWithText("← К чтению").performClick()
        compose.onNodeWithText("Новые слова поступили во время просмотра истории.").assertIsDisplayed()
        compose.onNodeWithText("История разговоров").assertDoesNotExist()
    }

    private fun openHistory() {
        openDrawer()
        compose.onNodeWithText("Настройки").performScrollTo().performClick()
        compose.onNodeWithText("Открыть историю").performScrollTo().performClick()
    }

    private fun openDrawer() = compose.onNodeWithTag("reader-menu").performClick()

    private fun summaryFixture(id: String) = ConversationSummary(id = id,
        startedAt = Instant.parse("2026-12-08T15:10:00Z").toEpochMilli(),
        endedAt = Instant.parse("2026-12-08T15:15:00Z").toEpochMilli(), zoneId = "Europe/Moscow",
        title = "Встреча после обеда", body = "Договорились встретиться завтра после обеда.",
        coverageNote = "Итог включает только уверенно распознанные реплики.")

    /** These images contain only this test's public fixture, never a microphone or saved contacts. */
    private fun capturePublicFixture(name: String) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.noBackupFilesDir, "test-screenshots").apply { check(isDirectory || mkdirs()) }
        File(folder, name).outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
    }
}
