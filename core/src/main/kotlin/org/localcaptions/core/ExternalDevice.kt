package org.localcaptions.core

import kotlinx.coroutines.flow.Flow

/** Audio from an external device, mono PCM at 16 kHz. */
interface ExternalAudioSource {
    val frames: Flow<ExternalFrame>
}

enum class SpeakerRole { SELF, OTHER }

data class ExternalFrame(
    val startSample: Long,
    val pcm: ShortArray,
    val direction: Int?,
    val role: SpeakerRole?,
    /** A transport discontinuity immediately before this frame, even when timestamps are contiguous. */
    val gapBefore: Boolean = false,
    val directionWeight: Double = 1.0,
    val walking: Boolean = false,
)

interface CaptionSink {
    fun publish(snapshot: CaptionSnapshot)
}

enum class ExternalSpeakerKind { SELF, CONTACT, VOICE, UNKNOWN }

data class ExternalSpeaker(val id: String, val kind: ExternalSpeakerKind, val icon: Int? = null)

data class ExternalCaption(
    val speakerName: String,
    val speaker: ExternalSpeaker,
    val text: String,
    val isFinal: Boolean,
    val overlap: Boolean,
    val uncertain: Boolean,
    val speakerChange: Boolean,
    val muted: Boolean,
    val direction: Int?,
    val turnId: String,
)

data class CaptionSnapshot(val captions: List<ExternalCaption>)
