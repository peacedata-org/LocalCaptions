package org.localcaptions.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.flow.collectLatest
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode

private val Teal = Color(0xFF176B61)
private val LightColors = lightColorScheme(
    primary = Teal, onPrimary = Color.White, primaryContainer = Color(0xFFCCEDE4),
    secondary = Color(0xFF4D635E), background = Color(0xFFF6F8F5), surface = Color(0xFFF6F8F5),
    surfaceContainer = Color(0xFFEDF1EC), surfaceContainerHigh = Color(0xFFE7ECE6),
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FD5C3), onPrimary = Color(0xFF00382F), primaryContainer = Color(0xFF155047),
    secondary = Color(0xFFB4CCC4), background = Color(0xFF111613), surface = Color(0xFF111613),
    surfaceContainer = Color(0xFF1C241F), surfaceContainerHigh = Color(0xFF27302A),
)

private val ContactSaver = Saver<Contact?, List<Any>>(
    save = { contact ->
        if (contact == null) listOf(false)
        else listOf(true, contact.id, contact.name, contact.color, contact.note.orEmpty(), contact.type.name,
            contact.isSelf, contact.createdAt, contact.updatedAt)
    },
    restore = { value ->
        if (value[0] == false) null else Contact(id = value[1] as String, name = value[2] as String,
            color = value[3] as Long, note = (value[4] as String).ifBlank { null },
            type = ContactType.valueOf(value[5] as String), isSelf = value[6] as Boolean,
            createdAt = value[7] as Long, updatedAt = value[8] as Long)
    },
)

@Composable
private fun hasCompactHeight(): Boolean =
    with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() < 480.dp }

@Composable
fun CaptionsApp(state: AppUiState, actions: AppActions) {
    val dark = when (state.preferences.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(colorScheme = if (dark) DarkColors else LightColors) {
        val compactHeight = hasCompactHeight()
        val largeText = LocalDensity.current.fontScale >= 1.5f
        val compactChrome = compactHeight || largeText
        var screen by rememberSaveable { mutableIntStateOf(0) }
        var editingContact by rememberSaveable(stateSaver = ContactSaver) { mutableStateOf<Contact?>(null) }
        var editVisible by rememberSaveable { mutableStateOf(false) }
        var bindingSpeaker by remember { mutableStateOf<UiCaption?>(null) }
        var microphoneVisible by rememberSaveable { mutableStateOf(false) }
        var enrollmentConsent by remember { mutableStateOf<Contact?>(null) }
        var pendingSpeaker by rememberSaveable { mutableStateOf<String?>(null) }
        val names = remember { mutableStateMapOf<String, String>() }
        val sessionActive = state.listening || state.paused
        val reading = screen == 0
        ReaderImmersion(reading && !editVisible && !microphoneVisible && state.enrollment == null)
        BackHandler(enabled = screen != 0) { screen = 0 }
        LaunchedEffect(sessionActive) { if (!sessionActive) { bindingSpeaker = null; names.clear() } }

        Surface(Modifier.fillMaxSize()) {
            if (reading) CaptionReader(state, actions, names,
                speaker = bindingSpeaker,
                onSpeaker = { bindingSpeaker = it }, onCloseSpeaker = { bindingSpeaker = null },
                onCreateContact = { caption ->
                    pendingSpeaker = caption.speakerId; bindingSpeaker = null; editingContact = null; editVisible = true
                },
                onSettings = { bindingSpeaker = null; screen = 2 }, onContacts = { bindingSpeaker = null; screen = 1 },
                onHistory = { bindingSpeaker = null; screen = 3 },
                onMicrophone = { actions.onRefreshInputs(); microphoneVisible = true })
            else Scaffold(
                topBar = {
                    Column(Modifier.statusBarsPadding().padding(horizontal = 20.dp, vertical = if (compactChrome) 6.dp else 12.dp)) {
                        TextButton(onClick = { screen = 0 }) { Text("← К чтению") }
                    }
                },
            ) { inset ->
                Column(Modifier.fillMaxSize().padding(inset)) {
                    state.error?.let { error ->
                        Surface(color = MaterialTheme.colorScheme.errorContainer) {
                            Column(Modifier.fillMaxWidth().heightIn(max = if (compactChrome) 100.dp else 200.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
                                Text(error, color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                TextButton(onClick = actions.onDismissError) { Text("Понятно") }
                            }
                        }
                    }
                    when (screen) {
                        1 -> ContactsScreen(state, onAdd = { editingContact = null; editVisible = true },
                            onEdit = { editingContact = it; editVisible = true }, onEnroll = { enrollmentConsent = it })
                        2 -> SettingsScreen(state, actions, onMicrophone = { actions.onRefreshInputs(); microphoneVisible = true }, onHistory = { screen = 3 })
                        3 -> HistoryScreen(state, actions)
                    }
                }
            }
        }

        if (editVisible) ContactEditor(editingContact, onClose = { editVisible = false; pendingSpeaker = null },
            onSave = { contact ->
                actions.onSaveContact(contact)
                pendingSpeaker?.let { actions.onBindSpeaker(it, contact.id) }
                pendingSpeaker = null
                editVisible = false
            }, onDelete = { actions.onDeleteContact(it); editVisible = false },
            onEnroll = if (editingContact?.id in state.contacts.map { it.id }) {
                { contact -> editVisible = false; enrollmentConsent = contact }
            } else null,
            profileCount = state.profileCounts[editingContact?.id] ?: 0)

        if (microphoneVisible) MicrophoneSheet(state, actions) { microphoneVisible = false }
        enrollmentConsent?.let { contact ->
            ConsentDialog(contact, onDismiss = { enrollmentConsent = null }, onConfirm = {
                enrollmentConsent = null
                actions.onStartEnrollment(contact.id)
            })
        }
        state.enrollment?.let { EnrollmentDialog(it, state.contacts.firstOrNull { c -> c.id == it.contactId }, actions) }
        if (reading && state.error != null) AlertDialog(onDismissRequest = actions.onDismissError,
            title = { Text("Сообщение о разговоре") },
            text = { Text(state.error, modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())
                .semantics { liveRegion = LiveRegionMode.Assertive }) },
            confirmButton = { TextButton(onClick = actions.onDismissError) { Text("Понятно") } })
    }
}

@Composable
internal fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, detail: String? = null) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
internal fun SignalMeter(level: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Уровень микрофона", style = MaterialTheme.typography.labelMedium)
        LinearProgressIndicator(progress = { level.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(8.dp))
    }
}
