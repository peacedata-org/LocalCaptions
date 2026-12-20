package org.localcaptions.core

/**
 * Swappable online speaker tracker over mono 16 kHz PCM.
 * Implementations are thread-safe between the audio worker ([accept]/[flush]/[clear])
 * and the caption reader ([name]/[leaning]/[isWearer]).
 */
internal interface VoiceTracker {
    val settleMs: Long
    fun clear()
    /** New contacts or voice samples in the middle of a conversation. */
    fun contactsChanged() = clear()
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
    /** True when sustained loud close-talk speech does not match the calibrated wearer profile. */
    fun wearerMismatch(): Boolean = false
    /** Plain 1-based guest number (1, 2, ...) for promoted anonymous non-wearer tracks, or null. */
    fun guestNumber(start: Long, end: Long): Int? = null
    /** Export purity-gated 2.0 s embeddings for a promoted guest to save into Contacts (no raw audio). */
    fun exportGuestProfiles(guestNumber: Int, maxSamples: Int = 5): List<FloatArray> = emptyList()
    /** Optional high-rate (e.g. 160 ms GigaAM Layer 1 or G2 hardware) wearer log-odds hint. */
    fun offerWearerHint(timeMs: Long, logOdds: Double) {}
}
