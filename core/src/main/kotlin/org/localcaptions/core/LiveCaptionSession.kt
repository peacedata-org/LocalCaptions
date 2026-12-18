package org.localcaptions.core

/** Streaming identity, evidence and caption state shared by Android and deterministic host replay. */
open class LiveCaptionSession(
    protected val fullIdentityFreshnessMs: Long = 15_000,
    private val liteTrace: ((MatchDecision) -> Unit)? = null,
    private val vetoTrace: ((MatchDecision) -> Unit)? = null,
    private val slotTrace: (String, Long?, String?, String?) -> Unit = { _, _, _, _ -> },
    private val scoring: CaptionScoring = CaptionScoring.production,
) {
    protected var registry = SpeakerIdRegistry("")
    val store = SessionCaptionStore()
    protected val aligner = CaptionAligner()
    protected val liteAligner = CaptionAligner.lite()
    protected val lock = Any()
    protected val activities = mutableListOf<SpeakerActivity>()
    protected val results = linkedMapOf<String, AsrResult>()
    protected val liteSlots = mutableMapOf<String, LiteContacts.Slot>()
    protected val liteWindow = LiteWindow()
    protected val liteMemory = LiteVoiceMemory()
    protected var lastLiteEvidenceMs = 0L
    protected var liteNext = 0
    protected data class NamedEvidence(val contactId: String, val span: SpeechSpan)
    protected val liteVoiceEvidence = mutableMapOf<String, MutableList<SpeechSpan>>()
    protected val liteAutoEvidence = mutableMapOf<String, MutableList<NamedEvidence>>()
    protected data class FullIdentityEvidence(val contactId: String, val span: SpeechSpan, val validUntilMs: Long)
    protected val fullAutoEvidence = mutableMapOf<String, MutableList<FullIdentityEvidence>>()
    @Volatile protected var contacts = emptyList<Contact>()
    @Volatile protected var profiles = emptyList<VoiceProfile>()
    @Volatile protected var preferences = AppPreferences()
    @Volatile protected var latestMs = 0L
    var onChanged: () -> Unit = {}
    protected val historySamples = HistorySamples()
    private val captionVoices = CaptionVoices(scoring)
    private val promotion = SlotPromotion()
    protected fun clearLiteAudio() { liteWindow.clear(); captionVoices.clear(); promotion.clear() }

    /** ASR and the speaker worker may finish in either order. Keep the unassigned card until PCM is ready. */
    protected fun finishLite(extract: (FloatArray) -> FloatArray?) {
        val ready = synchronized(lock) { results.values.filter { it.isFinal && it.endMs <= captionVoices.endMs } }
        for (r in ready) {
            val model = "campplus"
            val version = "zh-en-16k-advanced-2023"
            val matcher = ContactMatcher(MatchThresholds(ordinarySimilarity = scoring.matchFloor, minimumSpeechMs = 700))
            val observations = mutableMapOf<Long, LiteWindow.Decision.Evidence>()
            val identify = { v: FloatArray ->
                matcher.identify(v, model, version, contacts, profiles, r.endMs - r.startMs, r.endMs,
                    automaticRecognition = preferences.automaticRecognition)?.let { m ->
                    if (scoring.top == 0) m else m.copy(acceptanceScore = scoring.score(v, m, profiles))
                }
            }
            val candidates = mutableMapOf<Long, String>()
            val cards = captionVoices.attribute(r, extract, identify, { start, id -> candidates[start] = id }) { evidence ->
                val id = liteMemory.resolve(evidence, { store.binding(it)?.source == BindingSource.MANUAL }) {
                    val sample = VoiceProfile(contactId = "lite", modelId = model, modelVersion = version,
                        embedding = evidence.vector, quality = ProfileQuality(evidence.speechMs))
                    checkNotNull(registry.resolveEvidence("lite:${++liteNext}", sample))
                }
                if (id != null) observations[evidence.span.startMs] = evidence
                if (id != null && preferences.saveSummaries) historySamples.offerLite(id, evidence, model, version)
                id ?: evidence.verifiedContact?.let { registry.resolve("named:$it") }
            }
            synchronized(lock) {
                if (results[r.segmentId] === r) {
                    results.remove(r.segmentId)
                    if (cards != null) synchronized(store) {
                        replaceCards(r, cards)
                        for (card in cards) {
                            val observation = observations[card.startMs] ?: continue
                            if (preferences.automaticRecognition)
                                promotion.observe(card, observation.vector, candidates[card.startMs], store, identify)
                        }
                    }
                }
            }
            if (cards != null) onChanged()
        }
    }

    protected fun advanceLite(chunk: AudioChunk, modelId: String?, modelVersion: String?,
        vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray?) {
        if (modelId == "campplus" && modelVersion == "zh-en-16k-advanced-2023" && preferences.asrModel == "gigaam-v4") {
            captionVoices.append(chunk)
            return finishLite(extract)
        }
        if (chunk.endMs - lastLiteEvidenceMs > 15_000) {
            liteMemory.id?.let { store.revokeAutomatic(it); liteSlots[it]?.interrupt() }
            liteMemory.deactivate()
        }
        if (modelId == null || modelVersion == null) return
        val directory = LiteContacts(modelId, modelVersion, contacts, profiles,
            preferences.automaticRecognition, liteTrace)
        val decision = liteWindow.accept(chunk, vad, extract, directory::probe)
        when (decision) {
            LiteWindow.Decision.Wait -> return
            LiteWindow.Decision.Reject -> {
                slotTrace(liteWindow.rejection ?: "reject", null, liteMemory.id, null)
                liteMemory.id?.let { id ->
                    val automatic = store.binding(id)?.source == BindingSource.AUTOMATIC
                    store.revokeAutomatic(id); liteSlots[id]?.interrupt()
                    if (automatic) liteMemory.deactivate()
                }
                realign(); return
            }
            is LiteWindow.Decision.Evidence -> Unit
        }
        val vector = decision.vector
        // A debug-only observation: explain high scores vetoed before naming, without updating any slot.
        if (decision.verifiedContact == null) vetoTrace?.let { trace ->
            ContactMatcher().identify(vector, modelId, modelVersion, contacts, profiles,
                decision.speechMs, chunk.endMs, automaticRecognition = preferences.automaticRecognition,
                trace = trace)
        }
        val previous = liteMemory.id
        val id = liteMemory.resolve(decision, { store.binding(it) != null }, confirmedContact = { track ->
            val bound = store.binding(track)
            if (bound?.source == BindingSource.MANUAL) null else liteSlots[track]?.confirmed(chunk.endMs)
                ?: bound?.contactId
        }) {
            val sample = VoiceProfile(contactId = "lite", modelId = modelId, modelVersion = modelVersion,
                embedding = vector, quality = ProfileQuality(decision.speechMs))
            checkNotNull(registry.resolveEvidence("lite:${++liteNext}", sample))
        }
        if (id == null) {
            slotTrace(liteMemory.rejection ?: "unresolved", decision.speechMs, previous, null)
            vector.fill(0f)
            previous?.let { store.revokeAutomatic(it); liteSlots[it]?.interrupt() }
            liteMemory.deactivate(); realign(); return
        }
        if (previous != null && previous != id) {
            store.revokeAutomatic(previous); liteSlots[previous]?.interrupt()
        }
        val slot = liteSlots.getOrPut(id) { LiteContacts.Slot() }
        val prior = slot.confirmed(chunk.endMs)
        val contact = directory.observe(slot, decision, chunk.endMs)
        if (contact == null || store.binding(id)?.contactId != contact) store.revokeAutomatic(id)
        slotTrace(if (contact == null) "abstain" else if (contact == prior) "hold" else "bind", decision.speechMs, id, contact)
        if (preferences.saveSummaries) historySamples.offerLite(id, decision, modelId, modelVersion)
        vector.fill(0f)
        lastLiteEvidenceMs = chunk.endMs
        val span = decision.span
        recordLiteVoiceEvidence(id, span)
        synchronized(lock) { activities.add(SpeakerActivity(id, span.startMs, span.endMs)); trimActivities(chunk.endMs) }
        if (contact != null) confirmLite(id, contact, span)
        realign()
    }

    private fun confirmLite(id: String, contact: String, span: SpeechSpan) = synchronized(lock) {
        if (store.binding(id)?.source == BindingSource.MANUAL) return@synchronized
        val promote = liteAutoEvidence[id].isNullOrEmpty()
        if (promote) {
            liteVoiceEvidence[id].orEmpty().forEach { recordLiteAutoEvidence(id, contact, it) }
            slotTrace("promote", span.endMs - span.startMs, id, contact)
        }
        recordLiteAutoEvidence(id, contact, span)
        store.bindAutomatic(id, contact, includePast = promote)
        Unit
    }

    private fun recordLiteVoiceEvidence(id: String, span: SpeechSpan) = synchronized(lock) {
        val spans = liteVoiceEvidence.getOrPut(id) { mutableListOf() }
        val previous = spans.lastOrNull()
        if (previous != null && span.startMs <= previous.endMs)
            spans[spans.lastIndex] = SpeechSpan(previous.startMs, maxOf(previous.endMs, span.endMs))
        else spans.add(span)
    }

    private fun recordLiteAutoEvidence(id: String, contact: String, span: SpeechSpan) = synchronized(lock) {
        val spans = liteAutoEvidence.getOrPut(id) { mutableListOf() }
        val previous = spans.lastOrNull()
        if (previous != null && previous.contactId == contact && span.startMs <= previous.span.endMs)
            spans[spans.lastIndex] = NamedEvidence(contact, SpeechSpan(previous.span.startMs, maxOf(previous.span.endMs, span.endMs)))
        else spans.add(NamedEvidence(contact, span))
    }

    private fun coveredBy(spans: List<SpeechSpan>, start: Long, end: Long): Boolean {
        var cursor = start
        for (span in spans.sortedBy { it.startMs }) {
            if (span.endMs <= cursor) continue
            if (span.startMs > cursor) return false
            cursor = maxOf(cursor, span.endMs)
            if (cursor >= end) return true
        }
        return false
    }

    private fun applyLiteConfidence(caption: Caption): Caption {
        val id = caption.speakerId ?: return caption
        val voice = liteVoiceEvidence[id] ?: return caption
        val binding = store.binding(id)
        if (binding?.source == BindingSource.MANUAL || liteAutoEvidence[id].isNullOrEmpty())
            return caption.copy(uncertain = caption.uncertain || !coveredBy(voice, caption.startMs, caption.endMs))
        val expected = caption.contactId ?: binding?.contactId
        val margin = if (expected == null) recoveryMarginMs else 0L
        val contact = namedInside(id, caption.startMs - margin, caption.endMs + margin)
        val confident = !caption.uncertain && contact != null && (expected == null || expected == contact)
        return caption.copy(contactId = if (confident) contact else caption.contactId, uncertain = !confident)
    }

    private fun namedInside(id: String, start: Long, end: Long) = liteAutoEvidence[id].orEmpty()
        .singleOrNull { it.span.startMs < end && it.span.endMs > start }
        ?.takeIf { it.span.startMs <= start && it.span.endMs >= end }?.contactId

    // Guard a full LITE window against competing voices and stale bindings.
    private val recoveryMarginMs = 2250L
    private val interiorNameMarginMs = 1800L

    private fun recoverInterior(result: AsrResult, aligned: List<Caption>): List<Caption> {
        val words = result.words
        if (!result.isFinal || !result.emissionWordTimings || liteAutoEvidence.isEmpty() ||
            aligned.any { !it.uncertain || it.speakerId?.let(store::binding)?.source == BindingSource.MANUAL } ||
            !result.validWordTimes() || words.joinToString(" ") { it.text } != result.text) return aligned
        val edges = listOf(result.startMs) + words.zipWithNext().map { (a, b) -> (a.endMs + b.startMs) / 2 } + result.endMs
        val labels = words.indices.map { i ->
            val start = edges[i] - recoveryMarginMs
            val end = edges[i + 1] + recoveryMarginMs
            val active = activities.filter { it.endMs > start && it.startMs < end }
            if (active.any { it.overlap }) return@map null
            val id = active.map { it.sessionSpeakerId }.distinct().singleOrNull() ?: return@map null
            // Keep the full competing-track veto, but allow a short gap in named
            // evidence at the outer edges of the guard, never inside the word.
            val contact = namedInside(id, edges[i] - interiorNameMarginMs, edges[i + 1] + interiorNameMarginMs) ?: return@map null
            val binding = store.binding(id)
            if (binding == null || binding.source == BindingSource.AUTOMATIC && binding.contactId == contact)
                id to contact else null
        }
        if (labels.all { it == null }) return aligned
        val cuts = listOf(0) + (1 until words.size).filter { labels[it] != labels[it - 1] } + words.size
        return cuts.zipWithNext().map { (a, b) ->
            val label = labels[a]
            Caption("${result.segmentId}:${edges[a]}", edges[a], edges[b], words.subList(a, b).joinToString(" ") { it.text },
                label?.first, label?.second, isFinal = true, uncertain = label == null)
        }
    }

    protected fun recordFullAutoEvidence(id: String, contact: String, span: SpeechSpan) = synchronized(lock) {
        fullAutoEvidence.getOrPut(id) { mutableListOf() }
            .add(FullIdentityEvidence(contact, span, span.endMs + fullIdentityFreshnessMs))
    }

    protected fun revokeFullAutomatic(id: String, fromMs: Long) {
        store.revokeAutomatic(id)
        synchronized(lock) {
            fullAutoEvidence[id]?.let { records ->
                records.indices.forEach { index ->
                    records[index] = records[index].copy(validUntilMs = minOf(records[index].validUntilMs, fromMs))
                }
            }
        }
    }

    /** Experimental score/freshness vetoes, not calibrated probabilities of speaker identity. */
    private fun applyFullConfidence(caption: Caption): Caption {
        val id = caption.speakerId ?: return caption
        val binding = store.binding(id)
        if (binding?.source == BindingSource.MANUAL) return caption
        val contact = caption.contactId ?: binding?.contactId ?: return caption
        val relevant = activities.filter { it.endMs > caption.startMs && it.startMs < caption.endMs }
        val clean = relevant.filter { it.sessionSpeakerId == id && !it.overlap && (it.score ?: 0f) >= .8f }
            .map { SpeechSpan(it.startMs, it.endMs) }
        val competing = relevant.any { it.sessionSpeakerId != id || it.overlap || (it.score ?: 0f) < .8f }
        val confidentCoverage = !competing && coveredBy(clean, caption.startMs, caption.endMs)
        val freshIdentity = fullAutoEvidence[id].orEmpty().any { evidence ->
            evidence.contactId == contact && evidence.span.startMs <= caption.endMs &&
                evidence.span.endMs <= caption.endMs + 3000 && caption.endMs <= evidence.validUntilMs &&
                caption.endMs - evidence.span.endMs <= fullIdentityFreshnessMs
        }
        return caption.copy(uncertain = caption.uncertain || !confidentCoverage || !freshIdentity)
    }
    protected fun acceptResult(result: AsrResult) {
        synchronized(lock) {
            results[result.segmentId] = result
            while (results.size > 120) results.remove(results.keys.first())
            results.entries.removeAll { latestMs - it.value.endMs > 60_000 }
        }
        realign()
    }
    protected fun realign() {
        synchronized(lock) {
            for (result in results.values) {
                val previous = store.segmentCaptions(result.segmentId)
                val hasLiteEvidence = liteVoiceEvidence.values.any { spans -> spans.any { it.endMs > result.startMs && it.startMs < result.endMs } }
                val aligned = (if (hasLiteEvidence) liteAligner else aligner).align(result, activities).map { fresh ->
                    val prior = previous.firstOrNull { it.id == fresh.id }
                        ?: previous.firstOrNull { it.startMs <= fresh.startMs && it.endMs >= fresh.endMs }
                    val confirmed = prior?.speakerId?.let { store.binding(it)?.status == BindingStatus.CONFIRMED } == true
                    val preserve = !hasLiteEvidence ||
                        confirmed || prior?.contactId != null
                    val emissionSplit = result.emissionWordTimings && fresh.id != result.segmentId
                    val identity = if (!emissionSplit && preserve && prior?.isFinal == true && prior.speakerId != null && (!prior.uncertain || confirmed)) {
                        // Keep confirmed authorship, but late overlap/conflict MUST make the text visible again.
                        fresh.copy(speakerId = prior.speakerId, contactId = prior.contactId,
                            overlap = prior.overlap || fresh.overlap,
                            uncertain = fresh.uncertain || fresh.speakerId != prior.speakerId || prior.overlap)
                    } else fresh
                    val safe = identity.copy(speakerId = identity.speakerId?.takeUnless { it.startsWith("pending:") },
                        detectedSpeakerIds = identity.detectedSpeakerIds.filterNot { it.startsWith("pending:") })
                    if (hasLiteEvidence) applyLiteConfidence(safe) else applyFullConfidence(safe)
                }
                val cards = if (hasLiteEvidence) recoverInterior(result, aligned) else aligned
                replaceCards(result, cards)
            }
        }
        onChanged()
    }
    protected fun trimActivities(now: Long) {
        activities.removeAll { now - it.endMs > 60_000 }
        val expired = liteVoiceEvidence.filter { (id, spans) ->
            id != liteMemory.id && spans.all { now - it.endMs > 60_000 }
        }.keys
        expired.forEach { liteVoiceEvidence.remove(it); liteAutoEvidence.remove(it) }
        fullAutoEvidence.values.forEach { records -> records.removeAll { now - it.validUntilMs > 60_000 } }
        fullAutoEvidence.entries.removeAll { it.value.isEmpty() }
    }
    private fun replaceCards(result: AsrResult, cards: List<Caption>) {
        store.replaceSegment(result.segmentId, if (g2Owner == null || !result.validWordTimes()) cards else cards.map { card ->
            val words = result.words.filter { it.startMs >= card.startMs && it.endMs <= card.endMs }
            if (words.joinToString(" ") { it.text } == card.text) card.copy(roleWords = words) else card
        })
    }

    @Volatile var g2Owner: G2Owner? = null
    fun visibleCaptions(): List<Caption> {
        val cards = store.visibleCaptions(contacts)
        val roles = g2Owner ?: return cards
        val self = contacts.firstOrNull { it.isSelf }?.id
        return cards.flatMap { roles.split(it, self) }.map { card ->
            val manual = card.speakerId?.let(store::binding)?.takeIf { it.source == BindingSource.MANUAL }
            if (manual != null && contacts.any { it.id == manual.contactId && !it.isSelf })
                card.copy(contactId = manual.contactId) else card
        }
    }
}
