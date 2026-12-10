package org.localcaptions.core

import kotlin.math.exp

/** Convert one Nemotron posterior step into the exact activity intervals used for caption alignment. */
fun fullSpeakerActivity(sessionId: String, epoch: Int, startMs: Long, frames: Int,
                        logits: FloatArray): List<SpeakerActivity> = buildList {
    // Split runs when overlap status changes. Never mark a mixed interval as clean speech.
    for (speaker in 0 until 8) {
        var start = -1
        var previousOverlap = false
        var minScore = 1f
        for (frame in 0..frames) {
            val scores = if (frame < frames) FloatArray(8) {
                1f / (1f + exp(-logits[frame * 8 + it]))
            } else FloatArray(8)
            val active = frame < frames && scores[speaker] > 0.5f
            val overlap = active && scores.count { it > 0.5f } > 1
            if (start >= 0 && (!active || overlap != previousOverlap)) {
                add(SpeakerActivity("$sessionId:full:$epoch:${speaker + 1}",
                    startMs + start * 10L, startMs + frame * 10L, minScore, previousOverlap))
                start = -1
            }
            if (active) {
                if (start < 0) { start = frame; minScore = 1f }
                previousOverlap = overlap
                minScore = minOf(minScore, scores[speaker])
            }
        }
    }
}.sortedWith(compareBy({ it.startMs }, { it.sessionSpeakerId }))
