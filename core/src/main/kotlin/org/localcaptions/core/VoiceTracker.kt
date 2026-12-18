package org.localcaptions.core

/**
 * Swappable online speaker tracker over mono 16 kHz PCM.
 * Implementations are thread-safe between the audio worker ([accept]/[flush]/[clear])
 * and the caption reader ([name]/[leaning]/[isWearer]).
 */
internal interface VoiceTracker {
    val settleMs: Long
    fun clear()
    fun accept(
        chunk: AudioChunk,
        contacts: List<String>,
        profiles: Map<String, List<FloatArray>>,
        ownerId: String?,
        extract: (FloatArray) -> FloatArray?,
    ): Boolean
    fun flush()
    fun name(start: Long, end: Long): String?
    fun leaning(start: Long, end: Long): String?
    fun isWearer(start: Long, end: Long): Boolean = false
    /** Optional high-rate (e.g. 160 ms GigaAM Layer 1 or G2 hardware) wearer log-odds hint. */
    fun offerWearerHint(timeMs: Long, logOdds: Double) {}
}
