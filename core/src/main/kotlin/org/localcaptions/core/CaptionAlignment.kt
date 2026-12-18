package org.localcaptions.core

import kotlin.math.max
import kotlin.math.min

internal fun AsrResult.validWordTimes() = words.isNotEmpty() && words.all {
    it.startMs >= startMs && it.endMs <= endMs && it.endMs > it.startMs
} && words.zipWithNext().all { (a, b) -> a.endMs <= b.startMs }

/** Time matching only. Segment-only ASR is never arbitrarily split into guessed words. */
class CaptionAligner(private val minimumCoverage: Float = .75f) {
    // Anonymous reader colour tolerates gaps; the app separately requires full evidence
    // for automatic contact identity/suppression. Competing speakers still veto assignment.
    companion object { fun lite() = CaptionAligner(.5f) }
    init { require(minimumCoverage in .5f..1f) }
    private data class Assignment(val speaker: String?, val overlap: Boolean, val uncertain: Boolean,
        val detectedSpeakerIds: List<String> = emptyList())

    fun align(result: AsrResult, activities: List<SpeakerActivity>): List<Caption> {
        if (result.text.isBlank()) return emptyList()
        val whole = assign(result.startMs, result.endMs, activities)
        val conflict = whole.overlap || whole.detectedSpeakerIds.size > 1
        // A pause can also precede an unidentified voice. Do not extend one known ID
        // across that pause merely because it covers half of the entire ASR segment.
        val pause = whole.speaker != null && result.words.zipWithNext().any { (a, b) -> b.startMs - a.endMs >= 800 }
        val emission = result.isFinal && result.emissionWordTimings && (conflict || pause) &&
            result.words.joinToString(" ") { it.text } == result.text
        val timed = (result.exactWordTimings || emission) && result.validWordTimes()
        if (!timed) {
            val a = whole
            return listOf(Caption(result.segmentId, result.startMs, result.endMs, result.text,
                a.speaker, isFinal = result.isFinal, overlap = a.overlap, uncertain = a.uncertain,
                detectedSpeakerIds = a.detectedSpeakerIds))
        }
        data class Group(val assignment: Assignment, val words: MutableList<WordTiming>)
        val groups = mutableListOf<Group>()
        result.words.forEach { word ->
            val a = assign(word.startMs, word.endMs, activities)
            if (groups.lastOrNull()?.assignment == a) groups.last().words.add(word)
            else groups.add(Group(a, mutableListOf(word)))
        }
        if (emission) {
            // Keep the entire original interval in the denominator; approximate emission
            // times are never sufficient evidence for automatic contact suppression.
            val parts = if (conflict) groups else {
                val runs = mutableListOf<MutableList<WordTiming>>()
                for (word in result.words) {
                    val run = runs.lastOrNull()
                    if (run == null || word.startMs - run.last().endMs >= 800) runs.add(mutableListOf(word))
                    else run.add(word)
                }
                runs.map { Group(assign(it.first().startMs, it.last().endMs, activities), it) }
            }
            val speakers = parts.map { it.assignment.speaker }.distinct()
            // Overlap hides the speaker of the words it touches, not of the whole line.
            if (if (whole.overlap) speakers.all { it == null } else if (conflict) speakers.filterNotNull().size < 2 else speakers.size < 2 || speakers.none { it != null })
                return align(result.copy(emissionWordTimings = false), activities)
            val boundaries = listOf(result.startMs) + parts.zipWithNext().map { (a, b) ->
                (a.words.last().endMs + b.words.first().startMs) / 2
            } + result.endMs
            return parts.mapIndexed { i, group ->
                val start = boundaries[i]; val end = boundaries[i + 1]
                val a = assign(start, end, activities)
                Caption("${result.segmentId}:$start", start, end, group.words.joinToString(" ") { it.text },
                    a.speaker.takeIf { it == group.assignment.speaker }, isFinal = true, overlap = a.overlap, uncertain = true,
                    detectedSpeakerIds = a.detectedSpeakerIds)
            }
        }
        return groups.map { group ->
            val first = group.words.first()
            Caption("${result.segmentId}:${first.startMs}", first.startMs, group.words.last().endMs,
                group.words.joinToString(" ") { it.text }, group.assignment.speaker,
                isFinal = result.isFinal, overlap = group.assignment.overlap, uncertain = group.assignment.uncertain,
                detectedSpeakerIds = group.assignment.detectedSpeakerIds)
        }
    }

    private fun assign(start: Long, end: Long, activity: List<SpeakerActivity>): Assignment {
        if (end <= start) return Assignment(null, false, true)
        val relevant = activity.filter { it.endMs > start && it.startMs < end }
        val boundaries = (listOf(start, end) + relevant.flatMap {
            listOf(max(start, it.startMs), min(end, it.endMs))
        }).distinct().sorted()
        var mixed = false
        val durations = mutableMapOf<String, Long>()
        boundaries.zipWithNext().forEach { (a, b) ->
            val active = relevant.filter { it.startMs < b && it.endMs > a }
            val speakers = active.map { it.sessionSpeakerId }.distinct()
            if (speakers.size > 1 || active.any { it.overlap }) mixed = true
            if (speakers.size == 1 && active.none { it.overlap }) {
                durations[speakers.single()] = (durations[speakers.single()] ?: 0) + b - a
            }
        }
        // Even a short identified interruption prevents whole-segment suppression.
        if (mixed) return Assignment(null, true, true)
        if (durations.size > 1) return Assignment(null, false, true, durations.keys.toList())
        if (durations.isEmpty()) return Assignment(null, false, true)
        val best = durations.entries.single()
        return if (best.value.toDouble() / (end - start) >= minimumCoverage)
            Assignment(best.key, false, false) else Assignment(null, false, true)
    }
}
