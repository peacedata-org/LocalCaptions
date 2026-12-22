package org.localcaptions.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.ConversationSummary
import org.localcaptions.core.SummarySourceKind
import org.localcaptions.core.SummaryUtterance
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class CopyReplyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val conversation = listOf(
        line("1", "a", "Анна", "Наш адрес: улица Мира,", 0),
        line("2", "a", "Анна", "дом пять.", 2_000),
        line("3", "b", "Борис", "Да.", 4_000),
    )
    private var state by mutableStateOf(AppUiState(listening = true, captions = conversation))

    private fun line(id: String, speaker: String, name: String, text: String, startMs: Long) =
        UiCaption(id, speaker, name, text, timeLabel = "00:0$id", startMs = startMs, endMs = startMs + 1_500)

    private val clipboard get() = compose.activity.getSystemService(ClipboardManager::class.java)
    private val copied get() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

    private fun showReader() = compose.setContent { CaptionsApp(state, AppActions()) }

    /** Touches the first character of [word], or the empty space to the right of its line. */
    private fun press(word: String, long: Boolean = true, pastLineEnd: Boolean = false) {
        val node = compose.onNodeWithTag("reader-transcript")
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val layout = layouts.single()
        val offset = layout.layoutInput.text.text.indexOf(word)
        val box = layout.getBoundingBox(offset)
        // The node includes the scroll container, so its origin lies outside the transcript padding.
        val inset = with(compose.density) { Offset(14.dp.toPx(), 4.dp.toPx()) }
        val inText = if (pastLineEnd) box.center.copy(x = layout.size.width - 2f) else box.center
        node.performTouchInput { if (long) longClick(inText + inset) else click(inText + inset) }
    }

    private fun preview(text: String) = compose.onNodeWithTag("copy-reply-text").assertTextEquals(text)

    @Test fun longPressCopiesOnlyTheChosenReplyAfterConfirmation() {
        showReader()
        press("дом")
        // Both segments form one paragraph on screen; neither the name, the time nor the next voice is offered.
        preview("Наш адрес: улица Мира, дом пять.")
        assertNull(clipboard.primaryClip)
        compose.onNodeWithText("Копировать").performClick()

        val clip = clipboard.primaryClip!!
        assertEquals(1, clip.itemCount)
        assertEquals("Наш адрес: улица Мира, дом пять.", copied)
        assertEquals("Реплика", clip.description.label.toString())
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        compose.onNodeWithTag("copy-reply-text").assertDoesNotExist()
    }

    @Test fun cancelAndShortTapLeaveTheClipboardAlone() {
        showReader()
        press("дом")
        compose.onNodeWithText("Отмена").performClick()
        assertNull(clipboard.primaryClip)

        press("дом", long = false)
        compose.onNodeWithTag("reader-speaker-panel").assertExists()
        compose.onNodeWithTag("copy-reply-text").assertDoesNotExist()
        assertNull(clipboard.primaryClip)
    }

    @Test fun emptySpaceBesideAShortReplyStillSelectsIt() {
        showReader()
        press("Да.", pastLineEnd = true)
        preview("Да.")
    }

    @Test fun recognitionDoesNotChangeTheTextAlreadyOffered() {
        showReader()
        press("Да.")
        state = state.copy(captions = conversation.dropLast(1) + line("3", "b", "Борис", "Давайте иначе.", 4_000))
        preview("Да.")
        compose.onNodeWithText("Копировать").performClick()
        assertEquals("Да.", copied)
    }

    @Test fun menuOffersTheLatestReplyAndStepsBack() {
        showReader()
        compose.onNodeWithTag("caption-reader").fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .first { it.label == "Открыть управление разговором" }.let { action -> compose.runOnIdle { action.action() } }
        compose.onNodeWithText(COPY_REPLY).performScrollTo().performClick()

        preview("Да.")
        compose.onNodeWithText("Новее →").assertIsNotEnabled()
        compose.onNodeWithText("← Раньше").assertIsEnabled().performClick()
        preview("Наш адрес: улица Мира, дом пять.")
        compose.onNodeWithText("← Раньше").assertIsNotEnabled()
        compose.onNodeWithText("Копировать").performClick()
        assertEquals("Наш адрес: улица Мира, дом пять.", copied)
    }

    @Test fun screenReaderActionExistsOnlyWhenThereIsText() {
        showReader()
        fun actions() = compose.onNodeWithTag("reader-transcript").fetchSemanticsNode().config
            .getOrNull(SemanticsActions.CustomActions).orEmpty()
        val copy = actions().single { it.label == COPY_REPLY }
        compose.runOnIdle { copy.action() }
        preview("Да.")
        assertNull(clipboard.primaryClip)

        compose.onNodeWithText("Отмена").performClick()
        state = state.copy(captions = emptyList())
        compose.runOnIdle { assertTrue(actions().none { it.label == COPY_REPLY }) }
    }

    @Test fun lockedReaderIgnoresLongPress() {
        showReader()
        val bounds = compose.onNodeWithTag("reader-transcript").fetchSemanticsNode().boundsInRoot
        val onText = Offset(bounds.left + 100f, bounds.top + 40f)
        // The same touch opens the dialog before locking, so the locked result is meaningful.
        compose.onRoot().performTouchInput { longClick(onText) }
        preview("Наш адрес: улица Мира, дом пять.")
        compose.onNodeWithText("Отмена").performClick()

        compose.onNodeWithContentDescription("Заблокировать касания").performClick()
        compose.onRoot().performTouchInput { longClick(onText) }
        compose.onNodeWithTag("copy-reply-text").assertDoesNotExist()
    }

    @Test fun historyCopiesTheSingleLineThatWasHeld() {
        val summary = ConversationSummary("s", 0, 1_000, "UTC", "Встреча", "Текст", SummarySourceKind.TRANSCRIPT, "test")
        val lines = listOf(
            SummaryUtterance("1", 0, 500, "Позвоните в восемь.", speakerId = "a", speakerName = "Анна"),
            SummaryUtterance("2", 600, 900, "Квартира три."),
        )
        compose.setContent {
            HistoryScreen(AppUiState(summaries = listOf(summary)), AppActions(transcript = { flowOf(lines) })) {}
        }
        compose.onNodeWithTag("summary-open-s").performClick()

        compose.onNodeWithText("Позвоните в восемь.").performTouchInput { longClick() }
        preview("Позвоните в восемь.")
        assertNull(clipboard.primaryClip)
        compose.onNodeWithText("Копировать").performClick()
        assertEquals("Позвоните в восемь.", copied)

        // A line without a voice has nothing to sign, so a plain tap offers the copy too.
        compose.onNodeWithText("Квартира три.").performClick()
        preview("Квартира три.")
        compose.onNodeWithText("Копировать").performClick()
        assertEquals("Квартира три.", copied)
    }
}
