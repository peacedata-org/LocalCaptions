package org.localcaptions.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode
import kotlinx.coroutines.flow.first

internal fun calmColors(dark: Boolean): ColorScheme {
    fun tone(light: Long, night: Long) = Color(if (dark) night else light)
    val bg = tone(0xFFF0EFEC, 0xFF1A1B19)
    val surface = tone(0xFFFFFFFF, 0xFF252623)
    val ink = tone(0xFF212220, 0xFFF4F3ED)
    val sub = tone(0xFF61625C, 0xFFB6B7AF)
    val line = tone(0xFFD8D8D2, 0xFF40413C)
    val control = tone(0xFFECECE8, 0xFF353632)
    return (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = ink, onPrimary = surface, secondary = sub, onSecondary = surface,
        primaryContainer = control, onPrimaryContainer = ink, secondaryContainer = control, onSecondaryContainer = ink,
        background = bg, onBackground = ink, surface = surface, onSurface = ink, onSurfaceVariant = sub,
        surfaceContainerLowest = surface, surfaceContainerLow = surface, surfaceContainer = surface,
        surfaceContainerHigh = surface, surfaceContainerHighest = surface, surfaceVariant = control,
        surfaceTint = surface, outline = sub, outlineVariant = line, inversePrimary = control,
        error = ink, errorContainer = control, onError = surface, onErrorContainer = ink,
    )
}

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
fun CaptionsApp(state: AppUiState, actions: AppActions, resumed: Boolean = false, onAutoStart: () -> Unit = {}) {
    val dark = when (state.preferences.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) {
        val compactHeight = hasCompactHeight()
        val largeText = LocalDensity.current.fontScale >= 1.5f
        val compactChrome = compactHeight || largeText
        val settingsState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        var screen by rememberSaveable { mutableIntStateOf(0) }
        var editingContact by rememberSaveable(stateSaver = ContactSaver) { mutableStateOf<Contact?>(null) }
        var editVisible by rememberSaveable { mutableStateOf(false) }
        var bindingSpeaker by remember { mutableStateOf<String?>(null) }
        var microphoneVisible by rememberSaveable { mutableStateOf(false) }
        val sessionActive = state.listening || state.paused
        var highlight by rememberSaveable { mutableStateOf(SpeakerMode.FULL) }
        val reading = screen == 0
        val glasses = if (state.g2Enabled) glassesStatus(resumed, actions) else null
        val currentState by rememberUpdatedState(state)
        val autoStart by rememberUpdatedState(onAutoStart)
        LaunchedEffect(reading, resumed) {
            if (reading && resumed) {
                snapshotFlow { !currentState.busy && currentState.enrollment == null }.first { it }
                autoStart()
            }
        }
        ReaderImmersion(reading && !editVisible && !microphoneVisible && state.enrollment == null)
        BackHandler(enabled = screen != 0) { screen = 0 }
        LaunchedEffect(sessionActive) { if (!sessionActive) bindingSpeaker = null }

        Column(Modifier.fillMaxSize()) {
            if (state.reportRecording) ReportBanner(actions)
            if (reading && resumed && state.updateIdle) {
                val updates = androidx.lifecycle.viewmodel.compose.viewModel<Updates>()
                updates.offer?.let { version ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly) {
                            Text("Версия $version", Modifier.align(Alignment.CenterVertically))
                            Button({
                                updates.release?.let(updates::measure)
                                updates.postpone()
                                screen = 4
                            }) { Text("Обновить") }
                            TextButton(updates::postpone) { Text("Позже") }
                        }
                    }
                }
            }
            Surface(Modifier.fillMaxWidth().weight(1f), color = MaterialTheme.colorScheme.background) {
                if (reading) {
                    if (state.loading != null) ModelLoading()
                    else CaptionReader(state.copy(glasses = glasses), actions,
                        speaker = bindingSpeaker,
                        onSpeaker = { bindingSpeaker = it.speakerId }, onCloseSpeaker = { bindingSpeaker = null },
                        onSettings = { bindingSpeaker = null; screen = 2 }, onContacts = { bindingSpeaker = null; screen = 1 },
                        onMicrophone = { actions.onRefreshInputs(); microphoneVisible = true }, dark = dark, highlight = highlight, onHighlight = { highlight = it })
                } else Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    topBar = {
                        if (screen != 3) Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(horizontal = 20.dp, vertical = if (compactChrome) 6.dp else 12.dp)) {
                            TextButton(onClick = { screen = 0 }) { Text("← К чтению") }
                        }
                    },
                ) { inset ->
                    Column(Modifier.fillMaxSize().padding(inset).consumeWindowInsets(inset)) {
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
                                onOwner = { actions.recordOwner(state) }, onEdit = { editingContact = it; editVisible = true }, onEnroll = { actions.onStartEnrollment(it.id) }, onProbe = actions.onTestVoice)
                            2 -> settingsState.SaveableStateProvider("settings") {
                                SettingsScreen(state.copy(glasses = glasses), actions, onHistory = { screen = 3 })
                            }
                            4 -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                                val updates = androidx.lifecycle.viewmodel.compose.viewModel<Updates>()
                                if (updates.release == null) UpdateSettings(state, updates)
                                else UpdateDetails(state, updates)
                            }
                            3 -> HistoryScreen(state, actions, onReader = { screen = 0 })
                        }
                    }
                }
            }
        }

        if (editVisible) ContactEditor(editingContact, state.contacts, onClose = { editVisible = false },
            onSave = { contact ->
                actions.onSaveContact(contact)
                editVisible = false
            }, onClearProfiles = actions.onClearProfiles, onDelete = { actions.onDeleteContact(it); editVisible = false },
            onEnroll = { contact -> editVisible = false; actions.onSaveAndEnroll(contact) },
            profileCount = state.profileCounts[editingContact?.id] ?: 0)

        if (microphoneVisible) MicrophoneSheet(state, actions) { microphoneVisible = false }

        state.enrollment?.let { EnrollmentDialog(it, state.contacts.firstOrNull { c -> c.id == it.contactId }, actions, state.reportRecording) }
        LaunchedEffect(reading, state.error) {
            if (reading && state.error != null) {
                kotlinx.coroutines.delay(8_000)
                actions.onDismissError()
            }
        }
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
