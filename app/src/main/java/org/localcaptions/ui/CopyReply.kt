package org.localcaptions.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal const val COPY_REPLY = "Скопировать реплику"

/**
 * A frozen copy of the offered texts: recognition keeps running, but what the user reads is what gets copied.
 * Held in plain memory only, never in saved instance state.
 */
internal data class CopyChoice(val replies: List<String>, val index: Int = replies.lastIndex)

/** Only the words. Marked sensitive so Android does not show conversation text in its clipboard preview. */
private fun Context.copyReply(text: String) {
    val clip = ClipData.newPlainText("Реплика", text)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

/** Android itself confirms the copy, so there is no extra toast. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CopyReplyDialog(choice: CopyChoice, onChoice: (CopyChoice?) -> Unit) {
    val context = LocalContext.current
    val text = choice.replies[choice.index]
    AlertDialog(
        onDismissRequest = { onChoice(null) },
        // A small title leaves room for the reply itself in landscape with large text.
        title = { Text(COPY_REPLY, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                key(choice.index) {
                    Text(text, Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).testTag("copy-reply-text"),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                }
                if (choice.replies.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onChoice(choice.copy(index = choice.index - 1)) }, enabled = choice.index > 0) { Text("← Раньше") }
                    TextButton(onClick = { onChoice(choice.copy(index = choice.index + 1)) },
                        enabled = choice.index < choice.replies.lastIndex) { Text("Новее →") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { context.copyReply(text); onChoice(null) }) { Text("Копировать") } },
        dismissButton = { TextButton(onClick = { onChoice(null) }) { Text("Отмена") } },
    )
}
