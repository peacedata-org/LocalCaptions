package org.localcaptions.ml

import org.localcaptions.core.WordTiming

/** Pure publication policy over model token boundaries. No acoustic state is changed here. */
internal object GigaAmPublication {
    fun emissionWords(text: String, from: Int, to: Int, ends: IntArray, frames: IntArray,
        origin: Long, start: Long, end: Long): List<WordTiming> {
        val words = mutableListOf<WordTiming>()
        for (word in Regex("\\S+").findAll(text.substring(from, to))) {
            val first = ends.indexOfFirst { it > from + word.range.first }
            val last = ends.indexOfFirst { it > from + word.range.last }
            if (first < 0 || last < first) return emptyList()
            val a = (origin + frames[first] * 40L).coerceIn(start, end)
            val b = (origin + (frames[last] + 1) * 40L).coerceIn(a, end)
            if (b <= a) return emptyList()
            val previous = words.lastOrNull()
            if (previous != null && previous.endMs > a) {
                words[words.lastIndex] = previous.copy(text = previous.text + " " + word.value, endMs = maxOf(previous.endMs, b))
            } else words.add(WordTiming(word.value, a, b))
        }
        return words
    }

    fun nextSentenceBoundary(text: String, cursor: Int, ends: IntArray, endpoint: Boolean): Int? {
        for (index in ends.indices) {
            val start = if (index == 0) 0 else ends[index - 1]
            val end = ends[index]
            if (end <= cursor) continue
            val fragment = text.substring(maxOf(start, cursor), end)
            val terminal = fragment.indexOfLast { it == '.' || it == '!' || it == '?' }
            if (terminal < 0 || fragment.drop(terminal + 1).any { it.isLetterOrDigit() }) continue
            var boundary = end
            var next = index + 1
            // Consume complete ellipsis/quote punctuation tokens before deciding whether the next word begins.
            while (next < ends.size) {
                val previousEnd = if (next == 0) 0 else ends[next - 1]
                val following = text.substring(previousEnd, ends[next])
                if (following.isEmpty() || following.none { it.isLetterOrDigit() || it.isWhitespace() }) {
                    boundary = ends[next]; next++
                } else break
            }
            if (next == ends.size) {
                if (endpoint) return boundary
                continue
            }
            val nextStart = if (next == 0) 0 else ends[next - 1]
            // A dot followed directly by another digit is part of 15.30 / 09.12, not an endpoint.
            if (nextStart < text.length && text[nextStart].isWhitespace()) return boundary
        }
        return null
    }

    fun durationBoundary(text: String, cursor: Int, ends: IntArray, frames: IntArray,
        firstFrame: Int, maximumFrames: Int): Int? {
        for (index in frames.indices) {
            if (frames[index] - firstFrame < maximumFrames) continue
            val start = if (index == 0) 0 else ends[index - 1]
            val end = ends[index]
            for (position in maxOf(start, cursor + 1) until end) {
                if (text[position].isWhitespace()) return position
            }
        }
        return null
    }
}
