package org.localcaptions.devices.g2

import org.localcaptions.core.*
import org.localcaptions.ui.UiCaption

/** Per-conversation mapping: never expose session or contact IDs on the wire. */
internal class G2Snapshots {
    private val tracks = mutableMapOf<String, String>()
    // A turn outlives text and speaker revisions. Never send the underlying ASR/session key.
    private val turns = mutableMapOf<String, String>()

    @Synchronized fun build(captions: List<UiCaption>, muted: Set<String>, ownerOnly: Boolean = false,
        direction: (UiCaption) -> Int? = { null }): CaptionSnapshot {
        // The live G2 renderer uses one fixed (o_o) badge for unknown. Never leak a guest from a previous mode.
        val visible = captions.recentRows { it.isFinal }.map { row ->
            if (!ownerOnly) row else {
                val mine = row.isSelf && !row.uncertain && !row.overlap
                row.copy(speakerId = if (mine) G2Owner.SELF else null, contactId = null, isSelf = mine)
            }
        }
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
                muted = !ownerOnly && caption.speakerId != null && caption.speakerId in muted,
                direction = if (ownerOnly && caption.isSelf) null else direction(caption),
            )
        })
    }
}
