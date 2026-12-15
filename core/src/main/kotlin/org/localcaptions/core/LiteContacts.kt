package org.localcaptions.core

/** A probe votes for a contact, never for a new anonymous track. Hidden contacts still need strict audio. */
class LiteContacts(private val model: String, private val version: String, private val contacts: List<Contact>,
    private val profiles: List<VoiceProfile>, private val automatic: Boolean = true, private val hide: Boolean = true,
    private val trace: ((MatchDecision) -> Unit)? = null) {
    private fun identify(matcher: ContactMatcher, v: FloatArray, ms: Long, now: Long) = matcher.identify(v, model,
        version, contacts, profiles, ms, now, automaticRecognition = automatic, hideExcluded = hide, trace = trace)
    private fun ordinary(id: String) = contacts.any { it.id == id && it.type == ContactType.NORMAL }
    fun probe(v: FloatArray, fraction: Float, strict: Boolean): String? =
        identify(ContactMatcher(probeThresholds), v, (1500 * fraction).toLong(), 0)?.contactId?.takeIf { strict || ordinary(it) }

    class Slot {
        internal val entering = ContactMatcher()
        internal var contact: String? = null
        internal var last = 0L
        internal var misses = 0
        fun interrupt() = entering.reset()
        fun confirmed(now: Long) = contact?.takeIf { now - last in 0..4000 }
    }

    fun observe(slot: Slot, e: LiteWindow.Decision.Evidence, now: Long): String? {
        val prior = slot.confirmed(now)
        if (prior != null && automatic && ordinary(prior) && e.clean && !e.compact && e.speechMs >= 1500) {
            // Hysteresis applies only to the same ordinary slot. A weak window is not positive evidence,
            // but a single miss must not force a good next window through enrollment thresholds again.
            val vote = identify(ContactMatcher(holdThresholds), e.vector, e.speechMs, now)
            if ((e.verifiedContact == null || e.verifiedContact == prior) && vote?.contactId == prior) {
                slot.last = now; slot.misses = 0; return prior
            }
            if (++slot.misses >= 2) { slot.contact = null; slot.entering.reset() }
        }
        // The two different 1.5 s probes end 500–750 ms apart on real (non-compacted) PCM.
        // If both already independently named the same ordinary contact, verify the full window
        // rather than demanding two more nearly identical moving windows from a short sentence.
        val paired = e.verifiedContact?.let(::ordinary) == true && !e.compact && e.span.endMs - e.span.startMs >= 2000
        val match = if (e.verifiedContact != null) identify(if (paired) ContactMatcher(pairedThresholds) else slot.entering, e.vector, e.speechMs, now)
            else { slot.entering.reset(); null }
        if (match?.stable != true || match.contactId != e.verifiedContact) return null
        if (prior != null && prior != match.contactId && slot.contact == prior) return null
        slot.contact = match.contactId.takeIf(::ordinary); slot.last = now; slot.misses = 0
        return match.contactId
    }
    private companion object {
        val probeThresholds = MatchThresholds(ordinaryMargin = .16f, excludedSimilarity = .90f, excludedMargin = .22f,
            ordinaryObservations = 1, excludedObservations = 1, minimumSpeechMs = 1000)
        val pairedThresholds = MatchThresholds(ordinaryObservations = 1)
        val holdThresholds = MatchThresholds(ordinarySimilarity = .55f, ordinaryObservations = 1)
    }
}
