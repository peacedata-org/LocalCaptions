package org.localcaptions.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowInsets as PlatformInsets
import android.view.WindowInsetsController
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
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
import org.localcaptions.core.hasCaptionSpeaker
import org.localcaptions.core.startsReaderParagraph
import androidx.compose.ui.res.painterResource
import org.localcaptions.R
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode

// Alternate lighter and deeper markers so adjacent voices remain distinct in grayscale.
private val lightMarkers = listOf(0xFF83B4DA, 0xFFF2D18C, 0xFF9BA7CA, 0xFFBFE2BC, 0xFFD49784, 0xFFF0CCD9).map { Color(it) }
private val darkMarkers = listOf(0xFF244562, 0xFF816239, 0xFF44375E, 0xFF496D58, 0xFF593733, 0xFF80596B).map { Color(it) }

private val UiCaption.bound get() = contactId != null && !uncertain
private val UiCaption.label get() = if (isSelf) "Я" else speakerName
private val UiCaption.hasSpeaker get() = hasCaptionSpeaker(speakerId, uncertain, overlap)

@Composable
internal fun Glyph(resource: Int, description: String? = null) =
    Icon(painterResource(resource), description, Modifier.size(20.dp))

@Composable
private fun Badge(caption: UiCaption, color: Color) {
    Box(Modifier.size(32.dp).background(if (caption.isSelf) Color.Transparent else color,
        if (caption.bound) CircleShape else MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
        when {
            caption.isSelf -> Glyph(R.drawable.reader_self)
            caption.bound -> Text(caption.label.take(1), fontWeight = FontWeight.SemiBold)
            else -> Glyph(R.drawable.reader_wave)
        }
    }
}

internal tailrec fun Context.readerActivity(): Activity? = when (this) {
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
        val previousCutout = window?.attributes?.layoutInDisplayCutoutMode
        if (enabled) {
            window?.let { it.attributes = it.attributes.apply { layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES } }
            controller?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(PlatformInsets.Type.systemBars())
        } else controller?.show(PlatformInsets.Type.systemBars())
        onDispose {
            controller?.show(PlatformInsets.Type.systemBars())
            if (enabled && window != null && previousCutout != null) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = previousCutout }
            previousBehavior?.let { controller?.systemBarsBehavior = it }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptionReader(
    state: AppUiState, actions: AppActions, speaker: String?, onSpeaker: (UiCaption) -> Unit,
    onCloseSpeaker: () -> Unit,
    onSettings: () -> Unit, onContacts: () -> Unit, onMicrophone: () -> Unit,
    dark: Boolean, highlight: SpeakerMode, onHighlight: (SpeakerMode) -> Unit,
) {
    val list = rememberScrollState()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var followTail by rememberSaveable { mutableStateOf(true) }
    var locked by rememberSaveable { mutableStateOf(false) }
    val dragging by list.interactionSource.collectIsDraggedAsState()
    val openControls: () -> Unit = { onCloseSpeaker(); scope.launch { drawer.open() } }
    // A reply is the paragraph the user sees: neighbouring segments of one voice without a long pause.
    val paragraphs = remember(state.captions, state.g2Enabled, state.dictation) {
        readerParagraphs(state.captions, state.g2Enabled && !state.dictation)
    }
    // The offered text must not outlive its conversation, even while this reader stays composed.
    val ended = state.captions.isEmpty() && !state.listening && !state.paused
    var copying by remember(state.conversation, ended) { mutableStateOf<CopyChoice?>(null) }
    fun offerCopy(index: Int = paragraphs.lastIndex) {
        if (index in paragraphs.indices) copying = CopyChoice(paragraphs.map { it.replyText() }, index)
    }
    val accessibilityActions = buildList {
        add(CustomAccessibilityAction("Открыть управление разговором") { openControls(); true })
        if (paragraphs.isNotEmpty()) add(CustomAccessibilityAction(COPY_REPLY) { onCloseSpeaker(); offerCopy(); true })
    }

    BackHandler {
        locked = false // System Back remains an intentional escape to conversation controls.
        when {
            speaker != null -> onCloseSpeaker()
            drawer.isOpen -> scope.launch { drawer.close() }
            else -> openControls()
        }
    }
    val density = LocalDensity.current
    val cushionDp = (state.preferences.textSizeSp * 1.4f * 2.2f).dp
    val cushionPx = with(density) { cushionDp.roundToPx() }
    LaunchedEffect(dragging) { if (dragging) followTail = false }
    LaunchedEffect(list, cushionPx) {
        snapshotFlow { list.isScrollInProgress to (list.maxValue - list.value > cushionPx + 8) }.collectLatest { (scrolling, more) ->
            if (!scrolling && !more) followTail = true
        }
    }
    LaunchedEffect(state.captions.size, state.captions.lastOrNull()?.text, followTail, list.maxValue, cushionPx) {
        if (!followTail || state.captions.isEmpty()) return@LaunchedEffect
        // Advance only when new text reaches the bottom of the 2-row empty zone so 1-2 line retracts never bounce.
        if (list.maxValue - list.value > cushionPx) list.scrollTo(list.maxValue)
    }

    val speakers = remember(state.captions) { state.captions.filter { it.speakerId != null }.associateBy { it.speakerId }.values.toList() }
    val tracks = remember(state.captions) { state.captions.filter { it.hasSpeaker }.associateBy { it.speakerId }.values }
    val identified = remember(tracks) { tracks.distinctBy { it.personKey() } }
    val colors = remember(speakers, state.contacts, dark) {
        val palette = if (dark) darkMarkers else lightMarkers
        val voices = speakers.filterNot { it.isSelf }
        val first = voices.firstOrNull()
        val offset = if (first?.bound == true && state.contacts.any { it.id == first.contactId && it.color == 0xFF704D39 }) 1 else 0
        voices.mapIndexed { i, c -> c.speakerId to palette[(i + offset) % palette.size] }.toMap()
    }
    val contactMarkers = remember(state.contacts, dark) { state.contacts.associate { it.id to contactMarker(it.color, dark) } }
    fun marker(c: UiCaption) = if (c.bound) contactMarkers[c.contactId] ?: Color.Transparent else colors[c.speakerId] ?: Color.Transparent
    val mutedContacts = remember(state.contacts) { state.contacts.filter { it.type == ContactType.EXCLUDED }.map { it.id }.toSet() }
    fun muted(c: UiCaption) = c.hasSpeaker && (c.contactId?.let { it in mutedContacts } ?: (c.speakerId in state.mutedVoices))
    val close = { scope.launch { drawer.close() }; Unit }
    // Dialog windows can reveal the status bar without changing the host window's insets.
    val safeContent = WindowInsets.safeDrawing.union(WindowInsets.statusBarsIgnoringVisibility.only(WindowInsetsSides.Top))
    ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = !locked, drawerContent = {
        ModalDrawerSheet(windowInsets = safeContent, drawerContainerColor = MaterialTheme.colorScheme.background, drawerTonalElevation = 0.dp) {
            ReaderControlsPanel(state, actions, highlight, onHighlight, onClose = close, onSettings, onContacts, onMicrophone,
                onCopy = { close(); offerCopy() },
                people = {
                    if (drawer.isOpen || drawer.targetValue == DrawerValue.Open) identified.forEach { c ->
                        ReaderRow(onClick = if (c.isSelf) null else ({ close(); onSpeaker(c) })) {
                            Badge(c, marker(c))
                            Column(Modifier.weight(1f)) {
                                Text(c.label, fontStyle = if (c.isSelf) FontStyle.Italic else null)
                                if (!c.isSelf) Detail(if (c.bound) "Контакт" else "Новый голос")
                            }
                            if (!c.bound && !c.isSelf) SuggestionChip(onClick = { close(); onSpeaker(c) }, label = { Text("Назвать") })
                        }
                    }
                })
        }
    }) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(safeContent.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
        Column(Modifier.fillMaxSize().padding(bottom = 52.dp).then(if (locked) Modifier.clearAndSetSemantics { } else Modifier).testTag("caption-reader").semantics {
            contentDescription = "Лента субтитров"; customActions = accessibilityActions
        }) {
            ReaderHeader(safeContent, identified, state.sound ?: state.error ?: if (state.g2Enabled && state.paused) "Субтитры на паузе" else if (identified.isEmpty() && state.captions.isEmpty())
                (if (state.listening) "Слушаю…" else state.status) else null, ::marker, openControls, ::muted, { c ->
                    val contact = state.contacts.firstOrNull { it.id == c.contactId }
                    if (contact == null) c.speakerId?.let(actions.onMuteVoice) else actions.onSaveContact(contact.copy(type =
                        if (muted(c)) ContactType.NORMAL else ContactType.EXCLUDED))
                }, onSpeaker, state.glasses)
            if (state.devicePlayback) Text("Звук устройства", Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            state.fallbackStatus?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            HorizontalDivider()
            val foreground = MaterialTheme.colorScheme.onSurface
            val gray = MaterialTheme.colorScheme.onSurfaceVariant
            val transcript = buildAnnotatedString {
                paragraphs.forEachIndexed { paragraphIndex, paragraph ->
                    if (paragraphIndex > 0) append("\n\n")
                    paragraph.forEachIndexed { index, caption ->
                        if (index > 0) append(" ")
                        pushStringAnnotation("caption", caption.id)
                        val quiet = muted(caption)
                        withStyle(SpanStyle(fontSize = if (quiet) (state.preferences.textSizeSp * .8f).sp else androidx.compose.ui.unit.TextUnit.Unspecified,
                            color = if (quiet || caption.isSelf) gray else foreground, fontStyle = if (caption.isSelf) FontStyle.Italic else null,
                            background = if (!quiet && !caption.isSelf && highlight != SpeakerMode.TEXT_ONLY && (highlight == SpeakerMode.FULL || caption.bound)) marker(caption) else Color.Transparent)) { append(caption.text) }
                        pop()
                    }
                }
            }
            var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
            fun captionIdAt(offset: Int) = transcript.getStringAnnotations("caption", offset, offset).firstOrNull()?.item
            val tap by rememberUpdatedState { offset: Int ->
                captionIdAt(offset)?.let { id -> state.captions.firstOrNull { it.id == id && it.hasSpeaker && !it.isSelf }?.let(onSpeaker) }
                Unit
            }
            val haptic = LocalHapticFeedback.current
            val replyAt by rememberUpdatedState { position: Offset ->
                layout?.getOffsetForPosition(position)?.let { offset ->
                    // A press to the right of a short line lands just past its last character.
                    (captionIdAt(offset) ?: captionIdAt((offset - 1).coerceAtLeast(0)))?.let { PressedReply(state.conversation, it) }
                }
            }
            var pressed by remember { mutableStateOf<PressedReply?>(null) }
            // A target that leaves the feed cancels the hold for good, even if the same line returns before it fires.
            SideEffect {
                pressed?.let { held ->
                    if (held.conversation != state.conversation || state.captions.none { it.id == held.captionId }) pressed = null
                }
            }
            // Lines may move while the finger is held: a target that is gone is never replaced by its neighbour.
            val longPress by rememberUpdatedState { target: PressedReply ->
                val index = paragraphs.indexOfFirst { paragraph -> paragraph.any { it.id == target.captionId } }
                if (target.conversation == state.conversation && index >= 0) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress); offerCopy(index)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopStart) {
            Text(transcript, Modifier.fillMaxWidth().verticalScroll(list).padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 14.dp + cushionDp).testTag("reader-transcript")
                .semantics { customActions = accessibilityActions }
                .pointerInput(Unit) {
                    detectTapGestures(onPress = { position -> pressed = replyAt(position) },
                        onLongPress = { pressed?.let(longPress) },
                        onTap = { position -> layout?.let { tap(it.getOffsetForPosition(position)) } })
                },
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = state.preferences.textSizeSp.sp, lineHeight = (state.preferences.textSizeSp * 1.4f).sp),
                onTextLayout = { layout = it })
            }
        }
        ReaderLocks(locked, { locked = it }, showLatest = !followTail && (list.maxValue - list.value > cushionPx + 8), onLatest = {
            scope.launch { list.animateScrollTo(list.maxValue); followTail = true }
        })
        }
    }
    if (speaker != null) {
        val selected = tracks.firstOrNull { it.speakerId == speaker && !it.isSelf }
        if (selected == null) LaunchedEffect(speaker) { onCloseSpeaker() }
        else ReaderSpeakerPanel(selected, marker(selected), state.contacts, actions, onCloseSpeaker)
    }
    copying?.let { choice -> CopyReplyDialog(choice) { copying = it } }
}

/** What lay under the finger when it landed. */
private data class PressedReply(val conversation: Int, val captionId: String)

/** Groups segments the way the transcript breaks them into paragraphs. */
private fun readerParagraphs(captions: List<UiCaption>, speechBreaks: Boolean): List<List<UiCaption>> {
    val paragraphs = mutableListOf<MutableList<UiCaption>>()
    captions.forEach { caption ->
        val previous = paragraphs.lastOrNull()?.last()
        val speechOnly = previous != null && speechBreaks && (!caption.hasSpeaker || !previous.hasSpeaker)
        if (previous == null || startsReaderParagraph(previous.personKey().takeUnless { speechOnly }, caption.personKey().takeUnless { speechOnly },
                previous.text, previous.isFinal, caption.startMs - previous.endMs)) paragraphs.add(mutableListOf(caption))
        else paragraphs.last().add(caption)
    }
    return paragraphs
}

/** Exactly the words on screen: no name, no time. */
private fun List<UiCaption>.replyText() = joinToString(" ") { it.text }.trim()

@Composable
private fun Detail(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun CaptionSizeControls(size: Int, onSize: (Int) -> Unit) {
    IconButton({ onSize((size - 2).coerceAtLeast(18)) }, enabled = size > 18,
        modifier = Modifier.semantics { contentDescription = "Уменьшить размер субтитров" }) { Text("А−") }
    Text(size.toString())
    IconButton({ onSize((size + 2).coerceAtMost(42)) }, enabled = size < 42,
        modifier = Modifier.semantics { contentDescription = "Увеличить размер субтитров" }) { Text("А+") }
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.large) { Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), content = content) }
}

@Composable
private fun ReaderRow(onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)).heightIn(min = 52.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun ReaderControlsPanel(state: AppUiState, actions: AppActions, highlight: SpeakerMode, onHighlight: (SpeakerMode) -> Unit, onClose: () -> Unit,
    onSettings: () -> Unit, onContacts: () -> Unit, onMicrophone: () -> Unit, onCopy: () -> Unit,
    people: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().testTag("reader-controls-panel").padding(12.dp)) {
        ReaderRow {
            Column(Modifier.weight(1f)) {
                Text("Собеседники", style = MaterialTheme.typography.headlineSmall)
                val start = state.startedAt.takeIf { state.listening || state.paused }
                val seconds by produceState(0L, start) {
                    if (start != null) while (true) { value = ((System.currentTimeMillis() - start) / 1000).coerceAtLeast(0); kotlinx.coroutines.delay(1000) }
                }
                Detail(state.status + if (start == null) "" else " · %02d:%02d".format(seconds / 60, seconds % 60))
            }
            IconButton(onClose) { Glyph(R.drawable.reader_close, "К тексту") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val context = LocalContext.current
            if (!state.g2Enabled && !state.devicePlayback) Group {
                Row(Modifier.fillMaxWidth().toggleable(state.continuePhone, role = androidx.compose.ui.semantics.Role.Switch,
                    onValueChange = { actions.onPhoneBackground() }), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(CONTINUE_PHONE)
                        Detail(when {
                            state.phoneBackground -> "Микрофон включён. Пауза — в уведомлении."
                            state.continuePhone -> "Включено. Во время разговора появится уведомление с кнопкой «Пауза»."
                            else -> "Только на экране. Если включить, микрофон продолжит работать в других приложениях. Пауза — в уведомлении."
                        })
                    }
                    Switch(checked = state.continuePhone, onCheckedChange = null)
                }
            }
            Group {
                GlassesSwitch(state, actions)
                HorizontalDivider()
                ReaderRow({ context.openEven() }) {
                    Glyph(R.drawable.reader_glasses); Text("Открыть Even", Modifier.weight(1f)); Glyph(R.drawable.reader_right)
                }
                state.fallbackStatus?.let { Detail(it) }
                if (!state.g2Enabled) Detail(G2_NOTICE)
                else state.glasses?.let { GlassesHint(it) }
            }
            Group(people)
            if (state.captions.isNotEmpty()) Group {
                ReaderRow(onCopy) {
                    Column(Modifier.weight(1f)) { Text(COPY_REPLY); Detail("Или удерживайте реплику в тексте") }
                    Glyph(R.drawable.reader_right)
                }
            }
            Detail("Чьи голоса узнавать")
            VoiceModes(state, actions)
            Detail("Разговор")
            Group {
                val modes = listOf(SpeakerMode.FULL, SpeakerMode.LITE, SpeakerMode.TEXT_ONLY)
                ReaderRow({ onHighlight(modes[(modes.indexOf(highlight) + 1) % modes.size]) }) {
                    Glyph(R.drawable.reader_marker); Text("Подсветка", Modifier.weight(1f))
                    Detail(when (highlight) { SpeakerMode.FULL -> "Все"; SpeakerMode.LITE -> "Знакомые"; SpeakerMode.OWNER -> "Только мой"; SpeakerMode.TEXT_ONLY -> "Без цвета" }); Glyph(R.drawable.reader_cycle)
                }
                HorizontalDivider()
                ReaderRow {
                    Glyph(R.drawable.reader_type); Text("Размер текста", Modifier.weight(1f))
                    CaptionSizeControls(state.preferences.textSizeSp, actions.onTextSize)
                }
                if (!state.g2Enabled && !state.devicePlayback) {
                    HorizontalDivider()
                    ReaderRow(if (!state.busy && state.enrollment == null) ({ actions.onDevicePlayback(); onClose() }) else null) {
                        Column(Modifier.weight(1f)) {
                            Text("Звук устройства")
                            Detail("Видео и музыка, если приложение разрешает. Не звонки.")
                        }
                        Glyph(R.drawable.reader_right)
                    }
                    HorizontalDivider()
                    ReaderRow(onMicrophone) {
                        Glyph(R.drawable.reader_mic)
                        Column(Modifier.weight(1f)) {
                            Text("Микрофон")
                            Detail(state.actualInput)
                        }
                        Glyph(R.drawable.reader_right)
                    }
                }
            }
            Group {
                val theme = state.preferences.theme
                ReaderRow({ actions.onTheme(ThemeMode.entries[(theme.ordinal + 1) % ThemeMode.entries.size]) }) {
                    Text("Тема", Modifier.weight(1f))
                    Detail(when (theme) { ThemeMode.SYSTEM -> "Как в системе"; ThemeMode.LIGHT -> "Светлая"; ThemeMode.DARK -> "Тёмная" })
                    Glyph(R.drawable.reader_cycle)
                }
                HorizontalDivider()
                ToggleRow("Не выключать экран во время разговора", state.preferences.keepScreenOn, actions.onKeepScreenOn)
                ToggleRow("Узнавать знакомых по голосу", state.preferences.automaticRecognition, actions.onAutomaticRecognition)
            }
            Group {
                listOf(Triple("Контакты", R.drawable.reader_contacts, onContacts), Triple("Настройки", R.drawable.reader_settings, onSettings)).forEachIndexed { index, (title, icon, navigate) ->
                    if (index > 0) HorizontalDivider()
                    ReaderRow(navigate) { Glyph(icon); Text(title, Modifier.weight(1f)); Glyph(R.drawable.reader_right) }
                }
            }
            if (state.canUndoBinding) TextButton(onClick = actions.onUndoBinding) { Text("Отменить последнее назначение имени") }
        }
        if (state.g2Enabled && !state.listening && !state.paused && !state.g2Stopped) return@Column
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val button = Modifier.weight(1f).heightIn(min = 50.dp)
            FilledTonalButton({ if (state.listening) actions.onPause() else actions.onStart(); onClose() }, button,
                enabled = state.listening || !state.busy, colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(6.dp)) {
                Glyph(if (state.listening) R.drawable.reader_pause else R.drawable.reader_play)
                Text(if (state.paused) "Продолжить" else if (state.listening) "Пауза" else "Начать")
            }
            if (state.listening || state.paused) Button({ actions.onStop(); onClose() }, button, shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(6.dp)) {
                Glyph(R.drawable.reader_stop); Text("Завершить")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSpeakerPanel(caption: UiCaption, color: Color, contacts: List<Contact>, actions: AppActions, onClose: () -> Unit) {
    var name by rememberSaveable(caption.speakerId) { mutableStateOf("") }
    var consent by rememberSaveable(caption.speakerId) { mutableStateOf(false) }
    fun bind(contact: Contact) {
        val id = caption.speakerId ?: return
        actions.onBindSpeaker(id, contact.id)
        if (consent && !caption.overlap) actions.onRememberSpeaker(id, contact.id)
        onClose()
    }
    ModalBottomSheet(onDismissRequest = onClose, contentWindowInsets = { WindowInsets.safeDrawing }, modifier = Modifier.testTag("reader-speaker-panel"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ReaderRow {
                Badge(caption, color)
                Column(Modifier.weight(1f)) { Detail(if (caption.bound) "Контакт" else "Новый голос"); Text(caption.label, style = MaterialTheme.typography.headlineSmall) }
                IconButton(onClose) { Glyph(R.drawable.reader_close, "К тексту") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(name, { name = it.take(120) }, label = { Text("Новый контакт") }, placeholder = { Text("Введите имя") }, singleLine = true, modifier = Modifier.weight(1f))
                Button({ caption.speakerId?.let { actions.onCreateSpeakerContact(it, Contact(name = name.trim()), consent && !caption.overlap) }; onClose() }, enabled = name.isNotBlank()) { Text("Создать") }
            }
            if (!caption.overlap) ReaderRow { Checkbox(consent, { consent = it }); Detail("Запомнить голос · только с согласия человека") }
            if (contacts.isNotEmpty()) {
                Text("Или привязать к контакту", style = MaterialTheme.typography.titleSmall)
                Group { contacts.forEachIndexed { index, contact ->
                    if (index > 0) HorizontalDivider()
                    ReaderRow({ bind(contact) }) {
                        Box(Modifier.size(32.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape), contentAlignment = Alignment.Center) { Text(contact.name.take(1)) }
                        Text(contact.name, Modifier.weight(1f)); Glyph(R.drawable.reader_right)
                    }
                } }
            }
        }
    }
}
