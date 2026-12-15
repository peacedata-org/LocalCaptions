package org.localcaptions.ui

import android.content.pm.ActivityInfo
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.localcaptions.R

@Composable
internal fun BoxScope.ReaderLocks(locked: Boolean, setLocked: (Boolean) -> Unit, showLatest: Boolean, onLatest: () -> Unit) {
    var fixed by rememberSaveable { mutableStateOf(false) }
    val activity = LocalContext.current.readerActivity()
    DisposableEffect(activity, fixed) {
        val previous = activity?.requestedOrientation
        if (fixed) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        onDispose { if (fixed && previous != null) activity.requestedOrientation = previous }
    }
    var hint by remember(locked) { mutableIntStateOf(0) }
    LaunchedEffect(hint) { if (hint > 0) { delay(2400); hint = 0 } }
    if (locked) Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { hint++ } })
    Column(Modifier.align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 2.dp), horizontalAlignment = Alignment.End) {
        if (locked && hint > 0) Surface(shape = CircleShape) {
            Text("Удерживайте, чтобы разблокировать", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
        }
        Row {
            if (!locked && showLatest) ReaderButton(R.drawable.reader_latest, "К новым репликам", action = onLatest)
            if (!locked) ReaderButton(if (fixed) R.drawable.reader_fixed else R.drawable.reader_rotate,
                if (fixed) "Разрешить поворот" else "Зафиксировать поворот", 1000) { fixed = !fixed }
            ReaderButton(if (locked) R.drawable.reader_locked else R.drawable.reader_unlocked,
                if (locked) "Разблокировать касания" else "Заблокировать касания", if (locked) 2000 else 0,
                faded = locked, onShort = { if (locked) hint++ }) { setLocked(!locked) }
        }
    }
}

@Composable
private fun ReaderButton(icon: Int, label: String, hold: Int = 0, faded: Boolean = false, onShort: () -> Unit = {}, action: () -> Unit) {
    var pressing by remember(hold) { mutableStateOf(false) }
    val progress by animateFloatAsState(if (pressing) 1f else 0f, tween(if (pressing) hold else 100, easing = LinearEasing), label = "Удержание")
    val currentAction by rememberUpdatedState(action)
    val short by rememberUpdatedState(onShort)
    val haptic = LocalHapticFeedback.current
    val ink = MaterialTheme.colorScheme.onSurface
    Box(Modifier.size(48.dp).semantics {
        role = Role.Button; contentDescription = label
        // Accessibility services can activate the same action without a timed physical gesture.
        onClick { currentAction(); true }
    }.pointerInput(hold) {
        awaitEachGesture {
            awaitFirstDown().consume()
            if (hold == 0) { waitForUpOrCancellation()?.let { it.consume(); currentAction() } }
            else {
                pressing = true
                try {
                    val released = withTimeoutOrNull(hold.toLong()) { waitForUpOrCancellation()?.let { it.consume(); short() }; true }
                    if (released == null) { haptic.performHapticFeedback(HapticFeedbackType.LongPress); currentAction() }
                } finally { pressing = false }
            }
        }
    }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(34.dp).alpha(if (pressing) .85f else if (faded) .15f else .42f)
            .background(ink.copy(alpha = .09f), CircleShape), contentAlignment = Alignment.Center) {
            Glyph(icon)
            if (progress > 0f) Canvas(Modifier.size(32.dp)) {
                drawArc(ink, -90f, progress * 360f, false, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}
