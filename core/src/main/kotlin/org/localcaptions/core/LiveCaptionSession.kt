package org.localcaptions.core

/** Streaming identity, evidence and caption state shared by Android and deterministic host replay. */
open class LiveCaptionSession(
    protected val fullIdentityFreshnessMs: Long = 15_000,
    private val liteTrace: ((MatchDecision) -> Unit)? = null,
    private val vetoTrace: ((MatchDecision) -> Unit)? = null,
    private val slotTrace: (String, Long?, String?, String?) -> Unit = { _, _, _, _ -> },
    naming: NameTracking = NameTracking(),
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
    @Volatile private var namingConfig = naming
    private val captionVoices = CaptionVoices()
    @Volatile private var voiceTrack: VoiceTracker = if (naming.useHybrid) HybridVoiceTracker(naming) else VoiceTrack(naming)
    private var tracking = false
    @Volatile private var ownerOnly = false

    protected fun setOwnerOnly(enabled: Boolean) = synchronized(lock) {
        if (ownerOnly != enabled) {
            // Do not rewrite finalized turns from the previous mode or lose manual assignments.
            results.entries.removeAll { it.value.isFinal }
            ownerOnly = enabled
        }
    }

    protected fun advanceOwner(chunk: AudioChunk, modelId: String = MODEL, modelVersion: String = VERSION,
        extract: (FloatArray) -> FloatArray?) {
        if (advanceNames(chunk, modelId, modelVersion, extract)) realign() else if (g2Owner != null) onChanged()
    }

    protected fun finishOwner() { voiceTrack.flush(); realign() }

    protected fun configureTracking(config: NameTracking) {
        namingConfig = config
        voiceTrack = if (config.useHybrid) HybridVoiceTracker(config) else VoiceTrack(config)
        synchronized(lock) { tracking = false }
    }
    protected fun clearLiteAudio() {
        liteWindow.clear(); captionVoices.clear()
        voiceTrack.clear()
        synchronized(lock) { tracking = false }
    }

    /** Settle every final, at the end of audio. */
    protected fun finishLite(extract: (FloatArray) -> FloatArray?) {
        voiceTrack.flush()
        settle(Long.MAX_VALUE, extract)
    }

    /** One stream of readings shared by all modes. Never mix embeddings from different models. */
    protected fun advanceNames(chunk: AudioChunk, modelId: String = MODEL, modelVersion: String = VERSION,
        extract: (FloatArray) -> FloatArray?): Boolean {
        val ownerId = wearerId()
        val ids = contacts.filter { !ownerOnly || it.id == ownerId }.mapTo(hashSetOf()) { it.id }
        val known = if (!preferences.automaticRecognition) emptyMap() else profiles.filter {
            it.contactId in ids && it.quality.usable && it.modelId == modelId && it.modelVersion == modelVersion
        }.groupBy({ it.contactId }, { it.embedding })
        return voiceTrack.accept(chunk, known.keys.sorted(), known, ownerId, extract)
    }

    private fun wearerId() = preferences.wearerContactId?.takeIf { g2Owner != null }
        ?: contacts.firstOrNull { it.isSelf }?.id

    private var liteModel = MODEL
    private var liteVersion = VERSION
    private fun track(chunk: AudioChunk, modelId: String, modelVersion: String, extract: (FloatArray) -> FloatArray?) {
        liteModel = modelId; liteVersion = modelVersion
        captionVoices.append(chunk)
        synchronized(lock) { tracking = true }
        if (advanceNames(chunk, modelId, modelVersion, extract)) showNames()
        settle(chunk.endMs - voiceTrack.settleMs, extract)
    }

    private class Group(val words: IntRange, val start: Long, val end: Long, val name: String?)

    /** Names come only from the voice track, one word at a time; uncertain words stay unnamed. */
    private fun groups(r: AsrResult): List<Group> {
        val words = if (r.validWordTimes()) r.words else listOf(WordTiming(r.text, r.startMs, r.endMs))
        val names = words.map { voiceTrack.name(it.startMs, it.endMs) }
        val cuts = listOf(0) + (1 until words.size).filter { names[it] != names[it - 1] } + words.size
        return cuts.zipWithNext { i, j ->
            Group(i until j, if (i == 0) r.startMs else words[i].startMs, if (j == words.size) r.endMs else words[j - 1].endMs, names[i])
        }
    }

    private fun card(r: AsrResult, g: Group): Caption {
        val guest = if (g.name == null) voiceTrack.guestNumber(g.start, g.end) else null
        val speakerId = g.name?.let { registry.resolve("named:$it") }
            ?: guest?.let { "guest:$it" }
        return Caption("${r.segmentId}:${g.words.first}", g.start, g.end, text(r, g),
            speakerId, g.name, isFinal = r.isFinal, uncertain = speakerId == null)
    }

    private fun text(r: AsrResult, g: Group) = if (g.words.last + 1 >= r.words.size && g.words.first == 0) r.text
        else r.words.slice(g.words).joinToString(" ") { it.text }

    private fun showNames() {
        synchronized(lock) { for (r in results.values) replaceCards(r, groups(r).map { card(r, it) }) }
        onChanged()
    }

    /** Give finals their last names. Unnamed speech gets an anonymous voice; if it may be a contact's, an
     * uncertain one, so that the reader can still say whose it was. */
    private fun settle(until: Long, extract: (FloatArray) -> FloatArray?) {
        val ready = synchronized(lock) { results.values.filter { it.isFinal && it.endMs <= minOf(until, captionVoices.endMs) } }
        for (r in ready) {
            val cards = groups(r).flatMap { g ->
                val shown = card(r, g)
                // Avoid double clustering on glasses. Phone recordings still need anonymous attribution.
                if (g.name != null || (g2Owner != null && namingConfig.useHybrid) || shown.speakerId != null) {
                    if (shown.speakerId != null) remember(shown, extract)
                    return@flatMap listOf(shown)
                }
                val unsure = voiceTrack.leaning(g.start, g.end) != null
                val part = r.copy(segmentId = shown.id, startMs = g.start, endMs = g.end, text = shown.text,
                    words = if (r.validWordTimes()) r.words.slice(g.words) else emptyList())
                captionVoices.attribute(part, extract, ::anonymous)?.mapIndexed { i, c -> c.copy(id = if (i == 0) shown.id else c.id, uncertain = unsure) }
                    ?: listOf(shown)
            }
            synchronized(lock) { if (results[r.segmentId] === r) { results.remove(r.segmentId); replaceCards(r, cards) } }
        }
        if (ready.isNotEmpty()) onChanged()
    }

    /** The longest named stretch up to 5 s; the voice model runs only when it beats the sample held. */
    private fun remember(c: Caption, extract: (FloatArray) -> FloatArray?) {
        val id = c.speakerId ?: return
        val ms = minOf(c.endMs - c.startMs, 5000)
        if (!preferences.saveSummaries || ms < 1500 || !historySamples.improves(id, ms)) return
        captionVoices.vector(c.startMs, c.startMs + ms, extract)?.let { historySamples.offer(id, it, ms, liteModel, liteVersion) }
    }

    private fun anonymous(evidence: LiteWindow.Decision.Evidence): String? {
        val id = liteMemory.resolve(evidence, { store.binding(it)?.source == BindingSource.MANUAL }) {
            checkNotNull(registry.resolveEvidence("lite:${++liteNext}", VoiceProfile(contactId = "lite", modelId = liteModel,
                modelVersion = liteVersion, embedding = evidence.vector, quality = ProfileQuality(evidence.speechMs))))
        }
        if (id != null && preferences.saveSummaries) historySamples.offerLite(id, evidence, liteModel, liteVersion)
        return id
    }

    protected fun advanceLite(chunk: AudioChunk, modelId: String?, modelVersion: String?,
        vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray?) {
        val supported = (modelId == MODEL && modelVersion == VERSION) ||
            (modelId == REDIMNET_MODEL && modelVersion == REDIMNET_VERSION)
        if (modelId != null && modelVersion != null && supported && preferences.asrModel == "gigaam-v4")
            return track(chunk, modelId, modelVersion, extract)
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
            ContactMatcher(MatchThresholds.forModel(modelId)).identify(vector, modelId, modelVersion, contacts, profiles,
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
        val contact = caption.contactId ?: binding?.contactId
        val tracked = if (!tracking && preferences.automaticRecognition && !caption.uncertain && !caption.overlap)
            voiceTrack.fullName(caption.startMs, caption.endMs) else null
        if (contact == null && tracked == null) return caption
        val relevant = activities.filter { it.endMs > caption.startMs && it.startMs < caption.endMs }
        val clean = relevant.filter { it.sessionSpeakerId == id && !it.overlap && (it.score ?: 0f) >= .8f }
            .map { SpeechSpan(it.startMs, it.endMs) }
        val single = relevant.none { it.sessionSpeakerId != id || it.overlap }
        // A track may name this interval, never bind the entire slot or suppress a new voice.
        if (tracked != null && single && clean.sumOf {
                minOf(it.endMs, caption.endMs) - maxOf(it.startMs, caption.startMs)
            } * 2 > caption.endMs - caption.startMs) {
            if ((contact != null && contact != tracked) || binding?.contactId?.let { it != tracked } == true)
                return caption.copy(contactId = null, uncertain = true)
            if (contacts.any { it.id == tracked && it.type == ContactType.NORMAL })
                return caption.copy(contactId = tracked)
        }
        if (contact == null) return caption
        val confidentCoverage = single && clean.size == relevant.size && coveredBy(clean, caption.startMs, caption.endMs)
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
        if (synchronized(lock) { tracking }) showNames() else realign()
    }
    protected fun realign() {
        synchronized(lock) {
            for (result in results.values) {
                if (ownerOnly) {
                    val mine = voiceTrack.fullName(result.startMs, result.endMs)
                    val card = Caption(result.segmentId, result.startMs, result.endMs, result.text,
                        mine?.let { registry.resolve("named:$it") }, mine, isFinal = result.isFinal, uncertain = mine == null)
                    replaceCards(result, listOf(card))
                    continue
                }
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
        store.replaceSegment(result.segmentId, if (g2Owner == null) cards else cards.map { card ->
            val words = result.words.filter { it.startMs >= card.startMs && it.endMs <= card.endMs }
            card.copy(phraseId = result.segmentId, roleWords = words.takeIf {
                result.validWordTimes() && it.joinToString(" ") { word -> word.text } == card.text
            }.orEmpty())
        })
    }

    /** Feed an external 160 ms wearer log-odds hint (e.g. from GigaAM Layer 1 or G2 hardware). */
    fun offerWearerHint(timeMs: Long, logOdds: Double) = voiceTrack.offerWearerHint(timeMs, logOdds)

    /** True when sustained loud close-talk speech does not match the calibrated wearer profile. */
    fun wearerMismatch(): Boolean = voiceTrack.wearerMismatch()

    /** Export purity-gated 2.0 s embeddings for a promoted anonymous guest to save into Contacts. */
    fun exportGuestProfiles(guestNumber: Int, maxSamples: Int = 5): List<FloatArray> =
        voiceTrack.exportGuestProfiles(guestNumber, maxSamples)

    @Volatile var g2Owner: G2Owner? = null
    fun visibleCaptions(conversation: Boolean = false): List<Caption> {
        val self = wearerId()
        val stored = store.visibleCaptions(contacts)
        val cards = if (!ownerOnly) stored else stored.map { card ->
            if (self != null && card.contactId == self) card
            else card.copy(speakerId = null, contactId = null, uncertain = true, detectedSpeakerIds = emptyList())
        }
        val roles = g2Owner
        val labeled = if (roles == null) cards else cards.flatMap { card ->
            val manual = card.speakerId?.let(store::binding)?.source == BindingSource.MANUAL
            if (conversation && manual) listOf(card) else roles.split(card, self, conversation, voiceTrack.isWearer(card.startMs, card.endMs))
        }.map { card ->
            val manual = card.speakerId?.let(store::binding)?.takeIf { it.source == BindingSource.MANUAL }
            if (manual != null && contacts.any { it.id == manual.contactId && !it.isSelf })
                card.copy(contactId = manual.contactId) else card
        }
        val out = if (conversation && roles != null) labeled.g2Phrases(latestMs) else labeled
        val filtered = if (!namingConfig.hideWearer) out else out.filterNot { card ->
            card.speakerId == G2Owner.SELF ||
                (self != null && card.contactId == self && !card.uncertain && !card.overlap) ||
                voiceTrack.isWearer(card.startMs, card.endMs)
        }
        val holdMs = namingConfig.uncertainHoldMs
        if (holdMs <= 0L) return filtered
        return filtered.filterNot { card ->
            !card.isFinal && card.uncertain && card.contactId == null && latestMs - card.startMs < holdMs
        }
    }

    private companion object {
        const val MODEL = "campplus"
        const val VERSION = "zh-en-16k-advanced-2023"
        const val REDIMNET_MODEL = "redimnet2-b3"
        const val REDIMNET_VERSION = "vox2-lm-16k-onnx"
    }
}
