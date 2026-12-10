package org.localcaptions.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.ClickableText
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.SpeakerMode

private val lightMarkers = listOf(0xFFFFD9C4, 0xFFCFE2FF, 0xFFD6EFCF, 0xFFE6D8FF, 0xFFFFD1E5, 0xFFFFEBAA, 0xFFBFEDE9, 0xFFE8D8C4).map { Color(it) }
private val darkMarkers = listOf(0xFF5A2E1A, 0xFF1B3A66, 0xFF24452A, 0xFF41296A, 0xFF622B48, 0xFF51471A, 0xFF17494A, 0xFF514032).map { Color(it) }
private val speakerDots = listOf(0xFFB96A35, 0xFF4076B8, 0xFF51864A, 0xFF865CB9, 0xFFB95783, 0xFF987D25, 0xFF388780, 0xFF987451).map { Color(it) }

private tailrec fun Context.readerActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.readerActivity()
    else -> null
}

@Composable
internal fun ReaderImmersion(enabled: Boolean) {
    val window = LocalContext.current.readerActivity()?.window
    DisposableEffect(window, enabled) {
        val controller = window?.insetsController
        val previousBehavior = controller?.systemBarsBehavior
        if (enabled) {
            controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsets.Type.systemBars())
        } else controller?.show(WindowInsets.Type.systemBars())
        onDispose {
            controller?.show(WindowInsets.Type.systemBars())
            previousBehavior?.let { controller?.systemBarsBehavior = it }
        }
    }
}

/** Reader has no persistent chrome. Panels are siblings of the list, so they cannot cover its text. */
@Composable
internal fun CaptionReader(
    state: AppUiState, actions: AppActions, names: MutableMap<String, String>, speaker: UiCaption?, onSpeaker: (UiCaption) -> Unit,
    onCloseSpeaker: () -> Unit, onCreateContact: (UiCaption) -> Unit,
    onSettings: () -> Unit, onContacts: () -> Unit, onHistory: () -> Unit, onMicrophone: () -> Unit,
    dark: Boolean,
) {
    val list = rememberScrollState()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var followTail by rememberSaveable { mutableStateOf(true) }
    val dragging by list.interactionSource.collectIsDraggedAsState()
    val openControls: () -> Unit = { onCloseSpeaker(); scope.launch { drawer.open() } }
    val accessibilityActions = listOf(CustomAccessibilityAction("Открыть управление разговором") { openControls(); true })

    BackHandler {
        when {
            speaker != null -> onCloseSpeaker()
            drawer.isOpen -> scope.launch { drawer.close() }
            else -> openControls()
        }
    }
    LaunchedEffect(dragging) { if (dragging) followTail = false }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collectLatest { (scrolling, more) ->
            if (!scrolling && !more) followTail = true
        }
    }
    LaunchedEffect(state.captions.size, state.captions.lastOrNull()?.text, followTail, list.maxValue) {
        if (followTail && state.captions.isNotEmpty()) list.scrollTo(list.maxValue)
    }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet {
            ReaderControlsPanel(state, actions, Modifier.fillMaxHeight(),
                onClose = { scope.launch { drawer.close() } }, onSettings = onSettings, onContacts = onContacts, onHistory = onHistory, onMicrophone = onMicrophone,
                followTail = followTail, onLatest = { followTail = true; scope.launch { list.scrollTo(list.maxValue) } })
        }
    }) {
    Box(Modifier.fillMaxSize().imePadding().testTag("caption-reader").semantics {
        contentDescription = "Лента субтитров"
        customActions = accessibilityActions
    }) {
        Column(Modifier.fillMaxSize()) {
        val speakers = state.captions.asReversed().filter { it.speakerId != null }.distinctBy { it.speakerId }.asReversed()
        val palette = if (dark) darkMarkers else lightMarkers
        val markers = remember { mutableMapOf<String, Int>() }
        fun markerIndex(id: String): Int = markers.getOrPut(id) { markers.size % palette.size }
        fun marker(id: String): Color = palette[markerIndex(id)]
        if (state.captions.isEmpty()) markers.clear()
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = openControls, modifier = Modifier.testTag("reader-menu").semantics { contentDescription = "Открыть управление разговором" }) { Text("⚙") }
            if (state.error != null) {
                Text(state.error, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            } else if (speakers.any { !it.isSelf }) {
            Text("${speakers.count { !it.isSelf }} · ", style = MaterialTheme.typography.labelMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                speakers.forEach { caption ->
                    Row(Modifier.clickable { onSpeaker(caption) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        val dot = if (caption.isSelf) MaterialTheme.colorScheme.onSurfaceVariant
                            else speakerDots[markerIndex(requireNotNull(caption.speakerId))]
                        Box(Modifier.size(9.dp).background(dot, CircleShape))
                        Text(if (caption.isSelf) "Я" else if (caption.uncertain) caption.voiceDescription?.let { "$it (?)" } ?: "Голос не определён" else names[caption.speakerId] ?: caption.speakerName, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            }
        }
        val foreground = MaterialTheme.colorScheme.onSurface
        val gray = MaterialTheme.colorScheme.onSurfaceVariant
        val transcript = buildAnnotatedString {
            state.captions.forEachIndexed { index, caption ->
                if (index > 0) append(if (caption.startMs - state.captions[index - 1].endMs >= 4_000) "\n\n" else " ")
                pushStringAnnotation("caption", caption.id)
                withStyle(SpanStyle(color = if (caption.isSelf) gray else foreground, fontStyle = if (caption.isSelf) FontStyle.Italic else null,
                    background = if (caption.isSelf) Color.Transparent else caption.speakerId?.let(::marker) ?: Color.Transparent)) { append(caption.text) }
                pop()
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.BottomStart) {
        ClickableText(transcript, Modifier.fillMaxWidth().verticalScroll(list).padding(14.dp).testTag("reader-transcript")
            .semantics { customActions = accessibilityActions },
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = state.preferences.textSizeSp.sp, lineHeight = (state.preferences.textSizeSp * 1.4f).sp),
            onClick = { offset -> transcript.getStringAnnotations("caption", offset, offset).firstOrNull()?.let { annotation ->
                state.captions.firstOrNull { it.id == annotation.item && it.speakerId != null }?.let(onSpeaker)
            } })
        }
        if (speaker != null) ReaderSpeakerPanel(speaker, state.contacts, actions, onCloseSpeaker,
                onName = { name -> speaker.speakerId?.let { if (name.isBlank()) names.remove(it) else names[it] = name } }, onCreate = { onCreateContact(speaker) })
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderControlsPanel(
    state: AppUiState, actions: AppActions, modifier: Modifier, onClose: () -> Unit,
    onSettings: () -> Unit, onContacts: () -> Unit, onHistory: () -> Unit, onMicrophone: () -> Unit,
    followTail: Boolean, onLatest: () -> Unit,
) {
    Surface(modifier.fillMaxWidth().testTag("reader-controls-panel"), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column {
            PanelHeading("Управление", onClose)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.status, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (!state.listening) actions.onStart() else actions.onPause(); onClose() },
                        enabled = state.listening || !state.busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(if (state.paused) "Продолжить разговор" else if (state.listening) "Приостановить" else "Начать разговор")
                    }
                    OutlinedButton(onClick = { actions.onStop(); onClose() }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Завершить разговор") }
                }
                if (!followTail) OutlinedButton(onClick = onLatest, modifier = Modifier.fillMaxWidth()) { Text("К новым репликам") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Текст ${state.preferences.textSizeSp}", Modifier.weight(1f))
                    OutlinedButton(onClick = { actions.onTextSize((state.preferences.textSizeSp - 2).coerceAtLeast(18)) }, enabled = state.preferences.textSizeSp > 18,
                        modifier = Modifier.semantics { contentDescription = "Уменьшить размер субтитров" }) { Text("A−") }
                    OutlinedButton(onClick = { actions.onTextSize((state.preferences.textSizeSp + 2).coerceAtMost(42)) }, enabled = state.preferences.textSizeSp < 42,
                        modifier = Modifier.semantics { contentDescription = "Увеличить размер субтитров" }) { Text("A+") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(SpeakerMode.LITE to "Знакомые голоса", SpeakerMode.FULL to "Все собеседники", SpeakerMode.TEXT_ONLY to "Только текст").forEach { (mode, title) ->
                        FilterChip(selected = (state.activeMode.takeIf { state.listening || state.paused } ?: state.preferences.speakerMode) == mode, onClick = { actions.onMode(mode) }, label = { Text(title) },
                            enabled = !state.busy && (mode != SpeakerMode.FULL || state.fullModeAvailable), modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                ToggleRow("Скрывать речь исключённых контактов", state.preferences.hideExcluded, actions.onHideExcluded)
                if (state.canUndoBinding) OutlinedButton(onClick = actions.onUndoBinding, modifier = Modifier.fillMaxWidth()) { Text("Отменить последнее назначение имени") }
                OutlinedButton(onClick = onMicrophone, modifier = Modifier.fillMaxWidth()) { Text("Микрофон: ${state.actualInput}") }
                OutlinedButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) { Text("Настройки") }
                OutlinedButton(onClick = onHistory, modifier = Modifier.fillMaxWidth()) { Text("История") }
                OutlinedButton(onClick = onContacts, modifier = Modifier.fillMaxWidth()) { Text("Контакты") }
            }
        }
    }
}

@Composable
private fun PanelHeading(title: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        TextButton(onClick = onClose) { Text("К тексту") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSpeakerPanel(
    caption: UiCaption, contacts: List<Contact>, actions: AppActions, onClose: () -> Unit,
    onName: (String) -> Unit, onCreate: () -> Unit,
) {
    var name by rememberSaveable(caption.speakerId) { mutableStateOf("") }
    var consent by rememberSaveable(caption.speakerId) { mutableStateOf(false) }
    var selected by rememberSaveable(caption.speakerId) { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onClose, modifier = Modifier.testTag("reader-speaker-panel")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(caption.speakerName, style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it; selected = null }, label = { Text("Назвать в этом разговоре") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                items(contacts, key = { it.id }) { contact ->
                    Row(Modifier.fillMaxWidth().clickable { selected = contact.id; name = contact.name }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == contact.id, onClick = { selected = contact.id; name = contact.name })
                        Text(contact.name)
                    }
                }
            }
            TextButton(onClick = onCreate) { Text("+ Новый контакт") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(consent, { consent = it }, enabled = selected != null && !caption.overlap)
                Text("Запомнить голос · только с согласия человека")
            }
            Button(onClick = {
                caption.speakerId?.let { id ->
                    actions.onBindSpeaker(id, selected)
                    onName(if (selected == null) name.trim() else "")
                    if (consent && !caption.overlap) selected?.let { actions.onRememberSpeaker(id, it) }
                }
                onClose()
            }, enabled = name.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Сохранить") }
        }
    }
}
