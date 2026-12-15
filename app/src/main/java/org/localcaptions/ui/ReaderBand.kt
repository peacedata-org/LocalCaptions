package org.localcaptions.ui

/** Physical pixels relative to the safe row, never including the camera or the menu. */
internal data class StripSpace(val x: Int, val width: Int)
internal data class ReaderBand(val menu: Int, val spaces: List<StripSpace>)

internal fun readerBand(width: Int, menuWidth: Int, left: Int, right: Int): ReaderBand? {
    val a = left.coerceIn(0, width); val b = right.coerceIn(a, width)
    if (a == b) return ReaderBand(0, listOf(StripSpace(menuWidth, (width-menuWidth).coerceAtLeast(0))))
    val menu = if (a >= menuWidth) 0 else if (width - b >= menuWidth) b else return null
    val afterMenu = if (menu == 0) menuWidth else 0
    val afterHole = if (menu == 0) b else b + menuWidth
    return ReaderBand(menu, listOf(StripSpace(afterMenu, a-afterMenu), StripSpace(afterHole, width-afterHole)).filter { it.width > 0 })
}

/** Put whole chips in the two physical regions before resorting to ellipsis/scrolling. */
internal fun readerBandHeight(status: Int, cutout: Int, fallback: Int) = maxOf(status, cutout).takeIf { it > 0 } ?: fallback

internal fun chipGroups(widths: List<Int>, spaces: List<StripSpace>): List<List<Int>> {
    if (spaces.size < 2) return spaces.map { widths.indices.toList() }
    var free = spaces.first().width
    val (left,right) = widths.indices.partition { i -> (widths[i] <= free).also { if (it) free -= widths[i] } }
    if (left.isEmpty() && right.isNotEmpty() && (right.size > 1 || spaces[0].width > spaces[1].width)) {
        val first = right.minBy { widths[it] }; return listOf(listOf(first), right-first)
    }
    return listOf(left,right)
}

internal fun UiCaption.stripLabel() = when {
    isSelf -> "Я"
    contactId != null -> speakerName
    else -> speakerName.substringBefore(" · ")
}
