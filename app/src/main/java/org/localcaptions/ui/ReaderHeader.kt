package org.localcaptions.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.localcaptions.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderHeader(safe: WindowInsets, speakers: List<UiCaption>, message: String?,
    marker: (UiCaption) -> Color, menuClick: () -> Unit, muted: (UiCaption) -> Boolean, toggleMute: (UiCaption) -> Unit, speakerClick: (UiCaption) -> Unit,
    glasses: GlassesStatus?, onSettings: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
        val d = LocalDensity.current
        val cutout = WindowInsets.displayCutout.getTop(d)
        val height = readerBandHeight(WindowInsets.statusBarsIgnoringVisibility.getTop(d), cutout, with(d) { 24.dp.roundToPx() })
        val hole = LocalView.current.rootWindowInsets?.displayCutout?.boundingRectTop
        val origin = safe.getLeft(d, LocalLayoutDirection.current) + with(d) { 6.dp.roundToPx() }
        val menu = with(d) { (if (glasses == null) 48.dp else 88.dp).roundToPx() }; val width = constraints.maxWidth
        val flat = checkNotNull(readerBand(width, menu, 0, 0))
        val band = if (cutout > 0 && hole != null && !hole.isEmpty) readerBand(width, menu, hole.left-origin, hole.right-origin) else flat
        val slots = band ?: flat
        val inset = if (band != null) 0 else cutout
        val center = if (band != null && cutout > 0 && hole != null && !hole.isEmpty) hole.exactCenterY().toInt() else height / 2
        val contentHeight = (2 * minOf(center, height-center)).coerceIn(1,height)
        val base = MaterialTheme.typography.labelMedium
        fun style(c: UiCaption) = base.copy(fontWeight = if (c.contactId != null) FontWeight.Bold else FontWeight.Normal,
            fontStyle = if (c.isSelf) FontStyle.Italic else FontStyle.Normal)
        val measure = rememberTextMeasurer()
        val widths = speakers.map { c -> measure.measure(c.stripLabel(), style(c), maxLines = 1).size.width + with(d) { 26.dp.roundToPx() } }
        val groups = chipGroups(widths, slots.spaces)
        val widest = slots.spaces.indices.maxByOrNull { slots.spaces[it].width }
        Box(Modifier.fillMaxWidth().padding(top = with(d) { inset.toDp() }).height(with(d) { height.toDp() })
            .padding(top = with(d) { (center-contentHeight/2).coerceAtLeast(0).toDp() },
                bottom = with(d) { (height-center-contentHeight/2).coerceAtLeast(0).toDp() }), contentAlignment = AbsoluteAlignment.CenterLeft) {
            Box(Modifier.absoluteOffset(x = with(d) { slots.menu.toDp() }).width(48.dp).fillMaxHeight()
                .clickable(role = Role.Button, onClick = menuClick).testTag("reader-menu"), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.reader_menu), "Открыть управление разговором", Modifier.size(18.dp))
            }
            if (glasses != null) Box(Modifier.absoluteOffset(x = with(d) { slots.menu.toDp() } + 48.dp)
                .width(40.dp).fillMaxHeight().clickable(role = Role.Button, onClick = onSettings), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.reader_glasses), "Очки Even G2: "+glasses.label, Modifier.size(20.dp),
                    tint = LocalContentColor.current.copy(alpha = if (glasses.audio) 1f else .45f))
            }
            slots.spaces.forEachIndexed { index, space ->
                val available = with(d) { space.width.toDp() }
                Box(Modifier.absoluteOffset(x = with(d) { space.x.toDp() }).width(available).fillMaxHeight().clipToBounds(),
                    contentAlignment = Alignment.CenterStart) {
                    if (message != null) {
                        if (index == widest) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = base, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                        groups[index].forEach { i ->
                            val c = speakers[i]
                            var menuOpen by remember(c.personKey()) { mutableStateOf(false) }
                            Box {
                                Row(Modifier.widthIn(max = available).fillMaxHeight().clickable { menuOpen = true }.padding(horizontal = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (c.isSelf) Icon(painterResource(R.drawable.reader_self), null, Modifier.size(16.dp))
                                    else Box(Modifier.size(16.dp).background(marker(c), CircleShape))
                                    Text(c.stripLabel(), style = style(c), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = if (c.isSelf) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                }
                                DropdownMenu(menuOpen, { menuOpen = false }) {
                                    DropdownMenuItem(text = { Text(if (muted(c)) "Вернуть" else "Приглушить") },
                                        onClick = { menuOpen = false; toggleMute(c) })
                                    DropdownMenuItem(text = { Text("Назвать") }, onClick = { menuOpen = false; speakerClick(c) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
