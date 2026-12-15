package org.localcaptions.ui

/** Physical pixels, relative to the usable row. Null means the controls must go below the cutout. */
internal data class ReaderBand(val menu: Int, val speakers: Int, val end: Int)

internal fun readerBand(width: Int, menuWidth: Int, left: Int, right: Int): ReaderBand? {
    val a = left.coerceIn(0, width)
    val b = right.coerceIn(a, width)
    if (a == b) return ReaderBand(0, menuWidth, width)
    if (a < menuWidth) return if (width - b >= 2 * menuWidth) ReaderBand(b, b + menuWidth, width) else null
    // Prefer the right of a central hole; by a right-hand camera use the space after the menu instead.
    return when {
        width - b >= menuWidth -> ReaderBand(0, b, width)
        a >= 2 * menuWidth -> ReaderBand(0, menuWidth, a)
        else -> null
    }
}
