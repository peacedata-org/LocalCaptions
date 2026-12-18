package org.localcaptions.devices.g2

import org.localcaptions.core.*
import org.localcaptions.ui.UiCaption

/** Per-conversation mapping: never expose session or contact IDs on the wire. */
internal class G2Snapshots {
    private val tracks = mutableMapOf<String, String>()
    // A turn outlives text and speaker revisions. Never send the underlying ASR/session key.
    private val turns = mutableMapOf<String, String>()

    @Synchronized fun build(captions: List<UiCaption>, muted: Set<String>, direction: (UiCaption) -> Int? = { null }): CaptionSnapshot {
        val visible = captions.recentRows { it.isFinal }
        return CaptionSnapshot(visible.mapIndexed { index, caption ->
            val known = !caption.uncertain && !caption.overlap
            val key = caption.speakerId?.takeIf { known } ?: "unknown"
            val track = tracks.getOrPut(key) { "s${tracks.size + 1}" }
            val kind = when {
                !known || caption.speakerId == null -> ExternalSpeakerKind.UNKNOWN
                caption.isSelf -> ExternalSpeakerKind.SELF
                caption.contactId != null -> ExternalSpeakerKind.CONTACT
                else -> ExternalSpeakerKind.VOICE
            }
            val previous = visible.getOrNull(index - 1)?.speakerId
            ExternalCaption(
                turnId = turns.getOrPut(caption.id) { "t${turns.size + 1}" },
                speakerName = if (!known || kind == ExternalSpeakerKind.UNKNOWN) "Собеседник" else if (caption.isSelf) "Я" else caption.speakerName,
                speaker = ExternalSpeaker(track, kind, if (kind == ExternalSpeakerKind.VOICE) caption.speakerId?.let(::voiceIcon) else null),
                text = caption.text,
                isFinal = caption.isFinal,
                overlap = caption.overlap,
                uncertain = caption.uncertain,
                speakerChange = index > 0 && caption.speakerId != previous,
                muted = caption.speakerId != null && caption.speakerId in muted,
                direction = direction(caption),
            )
        })
    }
}
