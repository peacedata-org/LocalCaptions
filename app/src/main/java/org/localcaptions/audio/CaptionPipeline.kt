package org.localcaptions.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.localcaptions.logFailure
import org.localcaptions.core.*
import org.localcaptions.ml.*
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

data class PipelineMetrics(val rtf: Double, val droppedAudioBlocks: Int, val captionCount: Int, val latestAudioMs: Long)

/** Bounded independent consumers of one PCM clock. All GPU calls stay on the speaker worker. */
class CaptionPipeline(private val models: ModelRepository, private val fullIdentityFreshnessMs: Long = 15_000) : Closeable {
    init { require(fullIdentityFreshnessMs in 1_000L..60_000L) }
    private val asrWorker = Executors.newSingleThreadExecutor { Thread(it, "captions-asr") }.asCoroutineDispatcher()
    private val speakerWorker = Executors.newSingleThreadExecutor { Thread(it, "captions-speakers") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var asrQueue: Channel<AudioChunk>? = null
    private var speakerQueue: Channel<AudioChunk>? = null
    private var asrJob: Job? = null
    private var speakerJob: Job? = null
    private var refreshJob: Job? = null
    private var asr: StreamingAsr? = null
    private var embedding: SherpaEmbedding? = null
    private var speechGate: SileroSpeechGate? = null
    private var full: FullDiarizer? = null
    @Volatile private var currentMode = SpeakerMode.TEXT_ONLY
    val effectiveMode: SpeakerMode get() = currentMode
    private var sessionId = ""
    private var registry = SpeakerIdRegistry("")
    @Volatile private var voiceTraits = VoiceTraits()
    val store = SessionCaptionStore()
    private val aligner = CaptionAligner()
    private val liteAligner = CaptionAligner.lite()
    private val lock = Any()
    private val activities = mutableListOf<SpeakerActivity>()
    private val results = linkedMapOf<String, AsrResult>()
    private val firstSeen = mutableMapOf<String, Long>()
    private val audioLock = Any()
    private val recentAudio = ArrayDeque<AudioChunk>()
    private val matchers = mutableMapOf<String, ContactMatcher>()
    private val liteSlots = mutableMapOf<String, LiteContacts.Slot>()
    private val liteWindow = LiteWindow()
    private val liteMemory = LiteVoiceMemory()
    private var lastLiteEvidenceMs = 0L
    private var liteNext = 0
    private var expectedSpeakerSample: Long? = null
    private var lastFullEmbedding = mutableMapOf<String, Long>()
    private val currentFullSpeakers = mutableSetOf<String>()
    private val quality = EnrollmentQualityEvaluator()
    private data class NamedEvidence(val contactId: String, val span: SpeechSpan)
    private val liteVoiceEvidence = mutableMapOf<String, MutableList<SpeechSpan>>()
    private val liteAutoEvidence = mutableMapOf<String, MutableList<NamedEvidence>>()
    private data class FullIdentityEvidence(val contactId: String, val span: SpeechSpan, val validUntilMs: Long)
    private val fullAutoEvidence = mutableMapOf<String, MutableList<FullIdentityEvidence>>()
    @Volatile private var contacts = emptyList<Contact>()
    @Volatile private var profiles = emptyList<VoiceProfile>()
    @Volatile private var preferences = AppPreferences()
    @Volatile private var active = false
    @Volatile private var latestMs = 0L
    @Volatile private var capturedSamples = 0L
    @Volatile private var asrEndMs = 0L
    @Volatile private var dropped = 0
    @Volatile private var asrComputeNs = 0L
    @Volatile private var speakerComputeNs = 0L
    @Volatile private var nemotronNs = 0L
    @Volatile private var embeddingNs = 0L
    @Volatile private var vadNs = 0L
    private val fullBudget = FullRealtimeBudget()

    private fun measuredEmbedding(pcm: FloatArray): FloatArray? {
        val start = System.nanoTime()
        return try { embedding?.extract(pcm) } finally { embeddingNs += System.nanoTime() - start }
    }

    private fun measuredVad(pcm: FloatArray): Float {
        val start = System.nanoTime()
        return try { speechGate?.speechFraction(pcm) ?: 0f } finally { vadNs += System.nanoTime() - start }
    }
    var onChanged: () -> Unit = {}
    var onStatus: (String) -> Unit = {}
    var onError: (String) -> Unit = {}
    var onMetrics: (String) -> Unit = {}
    var onModeChanged: (SpeakerMode) -> Unit = {}
    var onFullRealtime: (Boolean) -> Unit = {}
    suspend fun updateContacts(value: List<Contact>, vectors: List<VoiceProfile>) = withContext(speakerWorker) {
        // Re-reading the same transaction must not restart confirmation. A history sample can
        // retain its row id when moved to another contact.
        if (contacts != value || profiles.size != vectors.size || profiles.indices.any { i ->
                profiles[i].id != vectors[i].id || profiles[i].contactId != vectors[i].contactId }) {
            (matchers.keys + liteSlots.keys).forEach(store::revokeAutomatic)
            matchers.clear(); liteSlots.clear(); lastFullEmbedding.clear(); liteWindow.clear()
            contacts = value; profiles = vectors
            onChanged()
        }
    }
    private val historySamples = HistorySamples()
    fun takeHistorySamples() = historySamples.take()
    fun updatePreferences(value: AppPreferences) {
        preferences = value
        if (!value.saveSummaries) takeHistorySamples()
        onChanged()
    }

    suspend fun start(mode: SpeakerMode, onLoading: (LoadStage) -> Unit = {}): String {
        stop()
        takeHistorySamples()
        sessionId = UUID.randomUUID().toString()
        registry = SpeakerIdRegistry(sessionId)
        voiceTraits = VoiceTraits()
        store.clear()
        synchronized(audioLock) { recentAudio.clear() }
        synchronized(lock) {
            activities.clear(); results.clear(); firstSeen.clear()
            liteVoiceEvidence.clear(); liteAutoEvidence.clear()
            fullAutoEvidence.clear()
        }
        dropped = 0; asrComputeNs = 0; speakerComputeNs = 0; latestMs = 0; asrEndMs = 0; capturedSamples = 0
        nemotronNs = 0; embeddingNs = 0; vadNs = 0
        onLoading(LoadStage.SPEECH)
        withContext(asrWorker) {
            asr = when (preferences.asrModel) {
                "t-one" -> TOneAsr(models.directory("tone"))
                "gigaam-v4" -> GigaAMV4Asr(models.directory("gigaam-v4"))
                else -> error("Неизвестная модель распознавания")
            }.also { it.start(sessionId) }
        }
        if (mode != SpeakerMode.TEXT_ONLY) onLoading(LoadStage.VOICES)
        try { withContext(speakerWorker) { configureSpeaker(mode) } }
        catch (e: Exception) { withContext(asrWorker) { asr?.close(); asr = null }; throw e }
        active = true
        val aq = Channel<AudioChunk>(12).also { asrQueue = it }
        val sq = Channel<AudioChunk>(12).also { speakerQueue = it }
        asrJob = scope.launch(asrWorker) {
            var expected: Long? = null
            try {
                for (chunk in aq) {
                    if (expected != null && expected != chunk.startSample) {
                        // A gap cannot be fed into a stateful stream as contiguous audio.
                        asr?.flush()?.forEach(::acceptResult)
                        asr?.reset()
                    }
                    expected = chunk.startSample + chunk.pcm.size
                    val t = System.nanoTime()
                    asr?.acceptAudio(chunk)?.forEach(::acceptResult)
                    asrEndMs = chunk.endMs
                    asrComputeNs += System.nanoTime() - t
                }
                asr?.flush()?.forEach(::acceptResult)
            } catch (_: CancellationException) { }
            catch (failure: Exception) {
                logFailure("Pipeline.asr", failure)
                synchronized(lock) {
                    active = false
                    aq.cancel(); sq.cancel()
                    onError("Распознавание остановлено. Остановите разговор и начните снова.")
                }
                runCatching { asr?.close() }.onFailure { logFailure("Pipeline.closeAsr", it) }; asr = null
            }
        }
        speakerJob = scope.launch(speakerWorker) {
            try {
                for (chunk in sq) {
                    val t = System.nanoTime()
                    try {
                        processSpeaker(chunk)
                        updateVoiceTraits(chunk.endMs)
                        val checked = fullBudget.checked
                        val overloaded = currentMode == SpeakerMode.FULL && fullBudget.overloaded(
                            latestMs, minOf(asrEndMs, chunk.endMs), dropped)
                        if (overloaded) {
                            onFullRealtime(false)
                            configureSpeaker(SpeakerMode.LITE)
                            onModeChanged(currentMode)
                            onStatus("Телефон не успевает: включён режим «Знакомые голоса».")
                            onError("Телефон не успевает за «Все собеседники» — включены «Знакомые голоса».")
                        } else if (!checked && fullBudget.checked) onFullRealtime(true)
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        logFailure("Pipeline.speaker", failure)
                        configureSpeaker(SpeakerMode.TEXT_ONLY)
                        onModeChanged(currentMode)
                        onError("Определение голосов остановлено. Включён режим «Только текст»; можно выбрать другой режим.")
                    }
                    speakerComputeNs += System.nanoTime() - t
                }
            } catch (_: CancellationException) { }
        }
        refreshJob = scope.launch {
            while (isActive) {
                delay(250)
                onChanged()
                if (capturedSamples > 0) {
                    val rtf = metricsSnapshot().rtf
                    val audioNs = capturedSamples * (1e9 / 16000)
                    onMetrics(("RTF вычислений: %.2f · пропущено блоков: %d · буфер текста: %d" +
                        " · ASR: %.2f · Nemotron: %.2f · CAM++: %.2f · VAD: %.2f").format(
                        rtf, dropped, store.allCaptions().size, asrComputeNs / audioNs,
                        nemotronNs / audioNs, embeddingNs / audioNs, vadNs / audioNs))
                }
            }
        }
        return sessionId
    }

    /** Called on the recording thread: never waits for ML or UI. */
    fun accept(chunk: AudioChunk) {
        if (!active) return
        latestMs = chunk.endMs
        capturedSamples += chunk.pcm.size
        synchronized(audioLock) {
            recentAudio.addLast(chunk)
            while (recentAudio.isNotEmpty() && chunk.endMs - recentAudio.first().startMs > 30_000) recentAudio.removeFirst()
        }
        if (asrQueue?.trySend(chunk)?.isSuccess != true) reportDrop()
        if (currentMode != SpeakerMode.TEXT_ONLY && speakerQueue?.trySend(chunk)?.isSuccess != true) reportDrop()
    }
    private fun reportDrop() = synchronized(audioLock) {
        if (!active) return@synchronized
        dropped++
        if (dropped == 1 || dropped % 50 == 0) onError("Часть звука пропущена: вычисления не успевают. Попробуйте экономный режим.")
        Unit
    }
    suspend fun switchMode(mode: SpeakerMode): SpeakerMode {
        onStatus("Переключение режима…")
        withContext(speakerWorker) {
            val previous = currentMode
            try {
                configureSpeaker(mode)
            } catch (failure: Exception) {
                // Loading closed the previous GPU first. Restore it explicitly, never report a requested mode as active.
                try { configureSpeaker(previous) }
                catch (failure: Exception) { logFailure("Pipeline.restore", failure); configureSpeaker(SpeakerMode.TEXT_ONLY) }
                onModeChanged(currentMode)
                onStatus(if (currentMode == SpeakerMode.TEXT_ONLY) "Только текст · определение голосов недоступно" else "Предыдущий режим восстановлен")
                onChanged()
                val detail = if (currentMode == SpeakerMode.TEXT_ONLY)
                    "Работает только текст; выберите LITE после проверки моделей." else "Предыдущий режим восстановлен."
                throw IllegalStateException("Не удалось включить выбранный режим. $detail", failure)
            }
            onModeChanged(currentMode)
        }
        onStatus(if (active) "Идёт разговор · обработка на телефоне" else "Готово к разговору")
        onChanged()
        return currentMode
    }

    /** An actual microphone route change invalidates voice continuity while leaving ASR untouched. */
    /** No engine load or conversation stream mutation for enrollment. Null means FULL is cold. */
    suspend fun singleEnrollmentSpeaker(audio: AudioChunk): Boolean? = withContext(speakerWorker) {
        (full as? NemotronFullDiarizer)?.singleSpeaker(audio)
    }

    suspend fun resetSpeakerEpoch() = withContext(speakerWorker) {
        while (speakerQueue?.tryReceive()?.isSuccess == true) { /* discard pre-route pending speaker audio */ }
        registry.newEpoch()
        liteWindow.clear(); liteMemory.clear()
        lastLiteEvidenceMs = 0; expectedSpeakerSample = null
        matchers.clear(); liteSlots.clear(); lastFullEmbedding.clear(); currentFullSpeakers.clear()
        try { full?.start(sessionId, latestMs) }
        catch (failure: Exception) {
            logFailure("Pipeline.resetEpoch", failure)
            configureSpeaker(SpeakerMode.TEXT_ONLY)
            onModeChanged(currentMode)
            onError("После смены микрофона FULL не запустился. Включён режим «Только текст».")
        }
        onChanged()
    }
    private fun configureSpeaker(mode: SpeakerMode) {
        // Close before loading the next engine to avoid double RAM use.
        releaseSpeakerEngines()
        fullBudget.reset()
        currentMode = SpeakerMode.TEXT_ONLY
        liteWindow.clear(); liteMemory.clear()
        lastLiteEvidenceMs = 0
        expectedSpeakerSample = null; matchers.clear(); liteSlots.clear(); lastFullEmbedding.clear(); currentFullSpeakers.clear()
        registry.newEpoch()
        try {
            if (mode != SpeakerMode.TEXT_ONLY) {
                val file = models.directory("campplus").listFiles()?.firstOrNull { it.extension == "onnx" }
                    ?: error("CAM++ не установлен")
                val vadFile = models.directory("silero").listFiles()?.firstOrNull { it.extension == "onnx" }
                    ?: error("Silero VAD не установлен")
                embedding = SherpaEmbedding(file)
                speechGate = SileroSpeechGate(vadFile)
            }
            if (mode == SpeakerMode.FULL) {
                full = NemotronFullDiarizer(models.directory("nemotron"), models.hexagon).also { it.start(sessionId, latestMs) }
            }
            currentMode = mode
        } catch (failure: Exception) {
            releaseSpeakerEngines()
            throw failure
        }
    }
    private fun releaseSpeakerEngines() {
        runCatching { full?.close() }.onFailure { logFailure("Pipeline.close.full", it) }; full = null
        runCatching { embedding?.close() }.onFailure { logFailure("Pipeline.close.embedding", it) }; embedding = null
        runCatching { speechGate?.close() }.onFailure { logFailure("Pipeline.close.speechGate", it) }; speechGate = null
    }
    private fun processSpeaker(chunk: AudioChunk) {
        val expected = expectedSpeakerSample
        if (expected != null && expected != chunk.startSample) {
            // Never compare engine-local slots across missing audio.
            registry.newEpoch(); liteWindow.clear(); liteMemory.clear(); matchers.clear(); liteSlots.clear()
            lastLiteEvidenceMs = 0; currentFullSpeakers.clear(); lastFullEmbedding.clear()
                full?.start(sessionId, chunk.startMs)
        }
        expectedSpeakerSample = chunk.startSample + chunk.pcm.size
        when (currentMode) {
            SpeakerMode.TEXT_ONLY -> Unit
            SpeakerMode.LITE -> processLite(chunk)
            SpeakerMode.FULL -> {
                val start = System.nanoTime()
                val raw = try { full?.acceptAudio(chunk).orEmpty() }
                catch (failure: Exception) {
                    logFailure("Pipeline.full", failure)
                    configureSpeaker(SpeakerMode.TEXT_ONLY)
                    onModeChanged(currentMode)
                    onStatus("Только текст · FULL остановлен")
                    onError("FULL недоступен на этом устройстве. Включён режим «Только текст». Можно выбрать LITE.")
                    return
                } finally { nemotronNs += System.nanoTime() - start }
                val mapped = raw.map { it.copy(sessionSpeakerId = registry.known(it.sessionSpeakerId) ?: registry.pending(it.sessionSpeakerId)) }
                synchronized(lock) { activities.addAll(mapped); trimActivities(chunk.endMs) }
                for (slot in raw.map { it.sessionSpeakerId }.distinct()) {
                    if (registry.known(slot) == null) promoteFull(slot, chunk.endMs)
                }
                val confirmed = raw.mapNotNull { a -> registry.known(a.sessionSpeakerId)?.let { a.copy(sessionSpeakerId = it) } }
                currentFullSpeakers.addAll(confirmed.map { it.sessionSpeakerId })
                identifyFull(confirmed, chunk.endMs)
                realign()
            }
        }
    }
    private fun promoteFull(slot: String, now: Long) {
        val pending = registry.pending(slot)
        val run = cleanFullRuns(pending, now - 4000, .5f).lastOrNull() ?: return
        val start = maxOf(run.startMs, run.endMs - 2000)
        if (run.endMs - start < 750 || run.endMs - (lastFullEmbedding[pending] ?: -1000) < 500) return
        lastFullEmbedding[pending] = run.endMs
        val engine = embedding ?: return
        val pcm = samples(start, run.endMs) ?: return
        try {
            val duration = ((run.endMs - start) * measuredVad(pcm)).toLong()
            if (duration < 500) return
            val vector = measuredEmbedding(pcm) ?: return
            val id = try { registry.resolveEvidence(slot, VoiceProfile(contactId = slot, modelId = engine.modelId,
                modelVersion = engine.modelVersion, embedding = vector, quality = ProfileQuality(duration))) }
                finally { vector.fill(0f) }
            if (id != null) synchronized(lock) { activities.replaceAll { if (it.sessionSpeakerId == pending) it.copy(sessionSpeakerId = id) else it } }
        } finally { pcm.fill(0f) }
    }
    private fun processLite(chunk: AudioChunk) {
        if (chunk.endMs - lastLiteEvidenceMs > 15_000) {
            liteMemory.id?.let { store.revokeAutomatic(it); liteSlots[it]?.interrupt() }
            liteMemory.deactivate()
        }
        val engine = embedding ?: return
        val directory = LiteContacts(engine.modelId, engine.modelVersion, contacts, profiles,
            preferences.automaticRecognition, preferences.hideExcluded, MatchLog.lite)
        val decision = liteWindow.accept(chunk, ::measuredVad, ::measuredEmbedding, directory::probe)
        when (decision) {
            LiteWindow.Decision.Wait -> return
            LiteWindow.Decision.Reject -> {
                MatchLog.slot(liteWindow.rejection ?: "reject", null, liteMemory.id)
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
        if (decision.verifiedContact == null) MatchLog.veto?.let { trace ->
            ContactMatcher().identify(vector, engine.modelId, engine.modelVersion, contacts, profiles,
                decision.speechMs, chunk.endMs, automaticRecognition = preferences.automaticRecognition,
                hideExcluded = preferences.hideExcluded, trace = trace)
        }
        val previous = liteMemory.id
        val id = liteMemory.resolve(decision, { store.binding(it) != null }, confirmedContact = { track ->
            val bound = store.binding(track)
            if (bound?.source == BindingSource.MANUAL) null else liteSlots[track]?.confirmed(chunk.endMs)
                ?: contacts.firstOrNull { it.id == bound?.contactId && it.type == ContactType.NORMAL }?.id
        }) {
            val sample = VoiceProfile(contactId = "lite", modelId = engine.modelId, modelVersion = engine.modelVersion,
                embedding = vector, quality = ProfileQuality(decision.speechMs))
            checkNotNull(registry.resolveEvidence("lite:${++liteNext}", sample))
        }
        if (id == null) {
            MatchLog.slot(liteMemory.rejection ?: "unresolved", decision.speechMs, previous)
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
        MatchLog.slot(if (contact == null) "abstain" else if (contact == prior) "hold" else "bind", decision.speechMs, id, contact)
        if (preferences.saveSummaries) historySamples.offerLite(id, decision, engine.modelId, engine.modelVersion)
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
        // Only ordinary contacts may label prior anonymous speech on promotion. Never retro-hide text.
        val promote = contacts.any { it.id == contact && it.type == ContactType.NORMAL } && liteAutoEvidence[id].isNullOrEmpty()
        if (promote) {
            liteVoiceEvidence[id].orEmpty().forEach { recordLiteAutoEvidence(id, contact, it) }
            MatchLog.slot("promote", span.endMs - span.startMs, id, contact)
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
        val contact = binding?.contactId ?: caption.contactId
        val automatic = binding?.source != BindingSource.MANUAL && contact != null
        val voiceCovered = coveredBy(voice, caption.startMs, caption.endMs)
        val contactCovered = !automatic || coveredBy(liteAutoEvidence[id].orEmpty()
            .filter { it.contactId == contact }.map { it.span }, caption.startMs, caption.endMs)
        return caption.copy(uncertain = caption.uncertain || !voiceCovered || !contactCovered)
    }

    private fun recordFullAutoEvidence(id: String, contact: String, span: SpeechSpan) = synchronized(lock) {
        fullAutoEvidence.getOrPut(id) { mutableListOf() }
            .add(FullIdentityEvidence(contact, span, span.endMs + fullIdentityFreshnessMs))
    }

    private fun revokeFullAutomatic(id: String, fromMs: Long) {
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
        if (contacts.none { it.id == contact && it.type == ContactType.EXCLUDED }) return caption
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
    private fun identifyFull(newActivity: List<SpeakerActivity>, nowMs: Long) {
        for (id in newActivity.map { it.sessionSpeakerId }.distinct()) {
            if (nowMs - (lastFullEmbedding[id] ?: -10_000) < 1000) continue
            lastFullEmbedding[id] = nowMs
            val newStart = newActivity.filter { it.sessionSpeakerId == id }.minOf { it.startMs }
            // Require one contiguous, single-speaker interval; never concatenate a mixture into a profile.
            val identityRun = cleanFullRuns(id, nowMs - 4000, .8f).lastOrNull { it.endMs - it.startMs >= 2000 }
            val run = identityRun ?: if (preferences.saveSummaries) cleanFullRuns(id, nowMs - 4000, .5f)
                .filter { it.endMs - it.startMs >= 1500 }.maxByOrNull { it.endMs - it.startMs } else null
            if (run == null) { revokeFullAutomatic(id, newStart); matchers[id]?.reset(); continue }
            val start = maxOf(run.startMs, run.endMs - 3000)
            val pcm = samples(start, run.endMs) ?: continue
            val vector: FloatArray
            val speechFraction: Float
            try {
                speechFraction = measuredVad(pcm)
                if (speechFraction < .5f || (!preferences.saveSummaries && speechFraction < .8f)) { revokeFullAutomatic(id, start); matchers[id]?.reset(); continue }
                val audio = AudioChunk(sessionId, start * 16, 16000, pcm)
                if (!quality.evaluate(audio, listOf(SpeechSpan(audio.startMs, audio.endMs))).usableForProfile) {
                    revokeFullAutomatic(id, start); matchers[id]?.reset(); continue
                }
                vector = measuredEmbedding(pcm) ?: continue
            } finally { pcm.fill(0f) }
            val match = try {
                val duration = ((run.endMs - start) * speechFraction).toLong()
                embedding?.takeIf { preferences.saveSummaries }?.let { historySamples.offer(id, vector, duration, it.modelId, it.modelVersion) }
                if (identityRun == null || speechFraction < .8f) { matchers[id]?.reset(); null } else matchers.getOrPut(id) { ContactMatcher() }.identify(vector,
                    embedding!!.modelId, embedding!!.modelVersion, contacts, profiles,
                    ((run.endMs - start) * speechFraction).toLong(), nowMs,
                    automaticRecognition = preferences.automaticRecognition, hideExcluded = preferences.hideExcluded, trace = MatchLog.full)
            } finally { vector.fill(0f) }
            if (match?.stable == true) {
                val old = store.binding(id)
                if (old?.source == BindingSource.AUTOMATIC && old.contactId != match.contactId) revokeFullAutomatic(id, start)
                recordFullAutoEvidence(id, match.contactId, SpeechSpan(start, run.endMs))
                store.bindAutomatic(id, match.contactId)
            } else revokeFullAutomatic(id, start)
        }
    }

    /** Subtract every competing/overlap/low-confidence interval before merging contiguous FULL speech. */
    private fun cleanFullRuns(id: String, minimumStartMs: Long, minimumScore: Float): List<SpeechSpan> {
        val snapshot = synchronized(lock) { activities.filter { it.endMs > minimumStartMs } }
        val wanted = snapshot.filter { it.sessionSpeakerId == id && !it.overlap &&
            (it.score ?: 0f) >= minimumScore && it.endMs > minimumStartMs }
        val unsafe = snapshot.filter { it.sessionSpeakerId != id || it.overlap || (it.score ?: 0f) < minimumScore }
        val clean = wanted.flatMap { activity ->
            val start = maxOf(activity.startMs, minimumStartMs, 0)
            val end = activity.endMs
            val blockers = unsafe.filter { it.endMs > start && it.startMs < end }
            (listOf(start, end) + blockers.flatMap { listOf(maxOf(start, it.startMs), minOf(end, it.endMs)) })
                .distinct().sorted().zipWithNext().filter { (a, b) ->
                    b > a && blockers.none { it.startMs < b && it.endMs > a }
                }.map { (a, b) -> SpeechSpan(a, b) }
        }.sortedBy { it.startMs }
        return clean.fold(mutableListOf<SpeechSpan>()) { runs, span ->
            val previous = runs.lastOrNull()
            if (previous != null && span.startMs <= previous.endMs)
                runs[runs.lastIndex] = SpeechSpan(previous.startMs, maxOf(previous.endMs, span.endMs))
            else runs.add(span)
            runs
        }
    }

    /** Caller must obtain explicit consent. Session naming alone never calls this or trains a profile. */
    suspend fun rememberSpeaker(speakerId: String, contactId: String): List<VoiceProfile> = withContext(speakerWorker) {
        check(active && currentMode == SpeakerMode.FULL && speakerId in currentFullSpeakers) {
            "Для сохранения из разговора нужен подтверждённый чистый голос FULL. Запишите образец отдельно в контактах."
        }
        check(contacts.any { it.id == contactId }) { "Контакт уже удалён. Сначала создайте контакт." }
        val engine = checkNotNull(embedding) { "Модель голоса недоступна. Запишите образец отдельно." }
        val vad = checkNotNull(speechGate) { "Проверка речи недоступна. Запишите образец отдельно." }
        // A 30 s volatile ring cannot justify distant or mixed material. Do not splice separate runs.
        val earliest = synchronized(audioLock) { recentAudio.firstOrNull()?.startMs } ?: latestMs
        val run = cleanFullRuns(speakerId, earliest, .8f).lastOrNull { it.endMs - it.startMs >= 20_000 }
            ?: error("Недостаточно 20 секунд непрерывной чистой речи одного собеседника. Запишите образец отдельно в контактах.")
        val start = maxOf(run.startMs, run.endMs - 25_000)
        val pcm = samples(start, run.endMs)
            ?: error("Чистая речь уже вышла из временного буфера. Запишите образец отдельно в контактах.")
        val accepted = mutableListOf<VoiceProfile>()
        var usableMs = 0L
        var reference: FloatArray? = null
        try {
            var offset = 0
            val windowSize = 40_000 // 2.5 s, without overlap or duplicating evidence.
            while (offset + windowSize <= pcm.size) {
                val window = pcm.copyOfRange(offset, offset + windowSize)
                try {
                    val speechFraction = vad.speechFraction(window)
                    check(speechFraction >= .9f) { "В речи есть длинные паузы или шум. Запишите чистый образец отдельно в контактах." }
                    val audio = AudioChunk(sessionId, start * 16 + offset, 16000, window)
                    val report = quality.evaluate(audio, listOf(SpeechSpan(audio.startMs, audio.endMs)))
                    check(report.usableForProfile) { "Образец слишком тихий, искажённый или содержит шум. Запишите его отдельно в контактах." }
                    val vector = engine.extract(window)
                    try {
                        reference?.let { first ->
                            val similarity = if (first.size == vector.size) first.indices.sumOf { (first[it] * vector[it]).toDouble() } else -1.0
                            check(similarity >= .8) { "Голос меняется или смешан с другим. Запишите образец отдельно в контактах." }
                        } ?: kotlin.run { reference = vector.copyOf() }
                        val cleanMs = (2500 * speechFraction).toLong()
                        accepted.add(VoiceProfile(contactId = contactId, modelId = engine.modelId, modelVersion = engine.modelVersion,
                            embedding = vector, quality = ProfileQuality(cleanMs, report.clippingFraction, overlap = false)))
                        usableMs += cleanMs
                    } finally { vector.fill(0f) }
                } finally { window.fill(0f) }
                offset += windowSize
            }
            check(usableMs >= 20_000) { "Меньше 20 секунд пригодной речи. Дополните образец отдельной записью в контактах." }
            accepted.toList()
        } finally { pcm.fill(0f); reference?.fill(0f) }
    }
    private fun samples(startMs: Long, endMs: Long): FloatArray? = synchronized(audioLock) {
        val chunks = recentAudio.filter { it.endMs > startMs && it.startMs < endMs }
        if (chunks.isEmpty() || chunks.first().startMs > startMs || chunks.last().endMs < endMs) return@synchronized null
        val start = startMs * 16; val end = endMs * 16
        val result = FloatArray((end - start).toInt())
        var written = 0
        var expected = start
        for (chunk in chunks) {
            if (chunk.sampleRate != 16000 || chunk.sessionId != sessionId) { result.fill(0f); return@synchronized null }
            val from = maxOf(0L, start - chunk.startSample).toInt()
            val to = minOf(chunk.pcm.size.toLong(), end - chunk.startSample).toInt()
            if (to > from) {
                if (chunk.startSample + from != expected || written + to - from > result.size) {
                    result.fill(0f); return@synchronized null
                }
                chunk.pcm.copyInto(result, written, from, to)
                written += to - from; expected += to - from
            }
        }
        if (written == result.size) result else { result.fill(0f); null }
    }
    private fun acceptResult(result: AsrResult) {
        synchronized(lock) {
            results[result.segmentId] = result
            firstSeen.putIfAbsent(result.segmentId, android.os.SystemClock.elapsedRealtime())
            while (results.size > 120) { val key = results.keys.first(); results.remove(key); firstSeen.remove(key) }
            results.entries.removeAll { latestMs - it.value.endMs > 60_000 }
            firstSeen.keys.retainAll(results.keys)
        }
        realign()
    }
    private fun realign() {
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
                store.replaceSegment(result.segmentId, aligned)
            }
        }
        onChanged()
    }
    private fun trimActivities(now: Long) {
        activities.removeAll { now - it.endMs > 60_000 }
        val expired = liteVoiceEvidence.filter { (id, spans) ->
            id != liteMemory.id && spans.all { now - it.endMs > 60_000 }
        }.keys
        expired.forEach { liteVoiceEvidence.remove(it); liteAutoEvidence.remove(it) }
        fullAutoEvidence.values.forEach { records -> records.removeAll { now - it.validUntilMs > 60_000 } }
        fullAutoEvidence.entries.removeAll { it.value.isEmpty() }
    }
    fun visibleCaptions(): List<Caption> {
        val now = android.os.SystemClock.elapsedRealtime()
        return store.visibleCaptions(contacts, preferences.hideExcluded).filter { caption ->
            if (!active || currentMode == SpeakerMode.TEXT_ONLY || !preferences.hideExcluded ||
                contacts.none { it.type == ContactType.EXCLUDED } || caption.speakerId != null || caption.overlap) true
            else synchronized(lock) {
                val key = results.keys.firstOrNull { caption.id == it || caption.id.startsWith("$it:") }
                now - (firstSeen[key] ?: 0) >= 2500
            }
        }
    }
    fun metricsSnapshot(): PipelineMetrics = PipelineMetrics(
        if (capturedSamples == 0L) 0.0 else (asrComputeNs + speakerComputeNs) / 1e9 / (capturedSamples / 16000.0),
        dropped, store.allCaptions().size, latestMs)
    /** Pitch evidence follows speaker activity, not ASR segment boundaries. Text is optional. */
    private fun updateVoiceTraits(nowMs: Long) {
        val (candidates, spans) = synchronized(lock) {
            results.values.filter { it.isFinal && it.endMs >= nowMs - 30_000 && it.endMs <= nowMs - 1000 }
                .flatMap { store.segmentCaptions(it.segmentId) }.sortedBy { it.startMs } to activities.toList()
        }
        var changed = false
        for (caption in candidates) {
            val id = caption.speakerId ?: continue
            if (caption.isFinal && !caption.overlap && !caption.uncertain && caption.contactId == null &&
                store.binding(id)?.contactId == null) {
                val previous = voiceTraits.label(id)
                voiceTraits.observeText(id, caption.startMs, caption.endMs, caption.text)
                changed = changed || previous != voiceTraits.label(id)
            }
        }
        for (span in spans.sortedBy { it.startMs }) {
            val id = span.sessionSpeakerId
            if (span.overlap || store.binding(id)?.contactId != null || span.endMs > nowMs - 1000 ||
                span.endMs < nowMs - 30_000) continue
            val start = voiceTraits.evidenceStart(id, maxOf(span.startMs, nowMs - 30_000)) ?: continue
            if (span.endMs - start < 50 || spans.any { it.endMs > start && it.startMs < span.endMs &&
                    (it.overlap || it.sessionSpeakerId != id) }) continue
            val pcm = samples(start, span.endMs) ?: continue
            try { voiceTraits.observe(id, start, span.endMs, pcm, "") }
            finally { pcm.fill(0f) }
            changed = changed || voiceTraits.label(id) != null
        }
        if (changed) onChanged()
    }
    fun speakerName(id: String) = registry.label(id, voiceTraits.label(id))
    fun bind(id: String, contactId: String?) { store.bindManual(id, contactId); onChanged() }
    fun undo() { store.undoLastBinding(); onChanged() }
    fun deleteContact(id: String) { store.deleteContact(id); onChanged() }
    suspend fun stop(beforeClear: () -> Unit = {}) {
        active = false
        asrQueue?.close(); speakerQueue?.close()
        withTimeoutOrNull(4000) { asrJob?.join(); speakerJob?.join() }
        asrJob?.cancelAndJoin(); speakerJob?.cancelAndJoin(); refreshJob?.cancelAndJoin()
        asrQueue = null; speakerQueue = null
        withContext(asrWorker) { asr?.close(); asr = null }
        withContext(speakerWorker) { releaseSpeakerEngines(); currentMode = SpeakerMode.TEXT_ONLY }
        synchronized(audioLock) { recentAudio.forEach { it.pcm.fill(0f) }; recentAudio.clear() }
        synchronized(lock) { results.clear(); activities.clear(); firstSeen.clear() }
        liteWindow.clear()
        liteMemory.clear()
        synchronized(lock) { liteVoiceEvidence.clear(); liteAutoEvidence.clear(); fullAutoEvidence.clear() }
        beforeClear()
        store.clear()
        onChanged()
    }
    override fun close() { scope.cancel(); asrWorker.close(); speakerWorker.close() }
}
