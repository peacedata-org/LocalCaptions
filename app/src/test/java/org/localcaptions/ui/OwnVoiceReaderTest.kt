package org.localcaptions.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.font.FontStyle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.Contact
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OwnVoiceReaderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun identifiedOwnerHasShortLabelAndDistinctTranscriptStyle() {
        val owner = Contact.self()
        var selected: Contact? = null
        compose.setContent { CaptionsApp(AppUiState(listening = true, contacts = listOf(owner), captions = listOf(
            UiCaption("other", "a", "Стриж · низкий", "Ответ"),
            UiCaption("self", "b", owner.name, "Реплика", contactId = owner.id, isSelf = true))), AppActions(onSaveContact = { selected = it })) }
        compose.onNodeWithText("Я").assertExists(); compose.onNodeWithText("Стриж").assertExists()
        val text = compose.onNodeWithTag("reader-transcript").fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val other = text.spanStyles.first().item; val own = text.spanStyles.last().item
        assertEquals(FontStyle.Italic, own.fontStyle); assertNotEquals(other.color, own.color)
        assertEquals(androidx.compose.ui.graphics.Color.Transparent, own.background)
        compose.onNodeWithText("Я").performClick()
        compose.onNodeWithText("Назвать").assertDoesNotExist()
        compose.onNodeWithText("Приглушить").performClick()
        compose.runOnIdle { assertEquals(owner.copy(type=org.localcaptions.core.ContactType.EXCLUDED), selected) }
    }
}
