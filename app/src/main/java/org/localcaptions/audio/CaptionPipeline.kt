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
class CaptionPipeline(private val models: ModelRepository, fullIdentityFreshnessMs: Long = 15_000) :
    LiveCaptionSession(fullIdentityFreshnessMs, MatchLog.lite, MatchLog.veto, MatchLog::slot), Closeable {
    init { require(fullIdentityFreshnessMs in 1_000L..60_000L) }
    private val asrWorker = Executors.newSingleThreadExecutor { Thread(it, "captions-asr") }.asCoroutineDispatcher()
    private val speakerWorker = Executors.newSingleThreadExecutor { Thread(it, "captions-speakers") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal data class Input(val chunk: AudioChunk, val gap: Boolean = false, val phone: Boolean = false) {
        fun resume(queue: Channel<Input>, expected: Long?, reset: () -> Unit): AudioChunk {
            if (!gap && (expected == null || expected == chunk.startSample)) return chunk
            // Leave room for new frames so DROP_OLDEST cannot trigger a reset on every read.
            var latest = chunk
            if (!gap && expected != null) while (true) latest = queue.tryReceive().getOrNull()?.chunk ?: break
            reset()
            return latest
        }
    }
    private var asrQueue: Channel<Input>? = null
    private var speakerQueue: Channel<Input>? = null
    private var asrJob: Job? = null
    private var speakerJob: Job? = null
    private var refreshJob: Job? = null
    private var metricsJob: Job? = null
    private val uiDirty = Channel<Unit>(Channel.CONFLATED)
    private val recognizer = SessionEngine<StreamingAsr>()
    private val asr get() = recognizer.value
    private val embedder = SessionEngine<SpeakerEmbedding>()
    private val embedding get() = embedder.value
    private val gate = SessionEngine<SileroSpeechGate>()
    private val speechGate get() = gate.value
    @Volatile private var full: FullDiarizer? = null
    private var backupMic = false
    @Volatile private var currentMode = SpeakerMode.TEXT_ONLY
    val effectiveMode: SpeakerMode get() = currentMode
    private var sessionId = ""
    @Volatile private var voiceTraits = VoiceTraits()
    private val audioLock = Any()
    private val recentAudio = ArrayDeque<AudioChunk>()
    private val matchers = mutableMapOf<String, ContactMatcher>()
    private var expectedSpeakerSample: Long? = null
    private var lastFullEmbedding = mutableMapOf<String, Long>()
    private val currentFullSpeakers = mutableSetOf<String>()
    private val quality = EnrollmentQualityEvaluator()
    @Volatile private var active = false
    @Volatile private var capturedSamples = 0L
    @Volatile private var asrEndMs = 0L
    @Volatile private var streamStats = ""
    @Volatile private var asrDrops = 0
    @Volatile private var dropped = 0
    @Volatile private var asrComputeNs = 0L
    @Volatile private var speakerComputeNs = 0L
    @Volatile private var nemotronNs = 0L
    @Volatile private var embeddingNs = 0L
    @Volatile private var vadNs = 0L
    @Volatile private var wearerMismatchReported = false
    private val fullBudget = FullRealtimeBudget()

    private fun measuredEmbedding(pcm: FloatArray): FloatArray? {
        val start = System.nanoTime()
        return try {
            // FULL promotes anonymous slots from 750 ms. Enrollment's 1.5 s gate is not for captions.
            embedding?.captionVector(pcm)
        } finally { embeddingNs += System.nanoTime() - start }
    }

    private fun measuredVad(pcm: FloatArray): Float {
        val start = System.nanoTime()
        return try { speechGate?.speechFraction(pcm) ?: 0f } finally { vadNs += System.nanoTime() - start }
    }
    var onStatus: (String) -> Unit = {}
    var onError: (String) -> Unit = {}
    var onMetrics: (String) -> Unit = {}
    var onSignal: () -> Unit = {}
    var onModeChanged: (SpeakerMode) -> Unit = {}
    var onFullRealtime: (Boolean) -> Unit = {}
    suspend fun updateContacts(value: List<Contact>, vectors: List<VoiceProfile>) = withContext(speakerWorker) {
        // Re-reading the same transaction must not restart confirmation. A history sample can
        // retain its row id when moved to another contact.
        if (contacts.map { it.id } != value.map { it.id } || profiles.size != vectors.size || profiles.indices.any { i ->
                profiles[i].id != vectors[i].id || profiles[i].contactId != vectors[i].contactId }) {
            (matchers.keys + liteSlots.keys).forEach(store::revokeAutomatic)
            matchers.clear(); liteSlots.clear(); lastFullEmbedding.clear(); clearLiteAudio()
        }
        val calibrationChanged = preferences.wearerProfileId?.let { id ->
            profiles.firstOrNull { it.id == id }?.contactId != vectors.firstOrNull { it.id == id }?.contactId
        } == true
        contacts = value; profiles = vectors
        if (externalVad != null && calibrationChanged) resetTracking()
        onChanged()
    }
    fun takeHistorySamples() = historySamples.take()
    fun updatePreferences(value: AppPreferences) {
        val old = preferences
        preferences = value
        if (old.wearerProfileId != value.wearerProfileId || old.wearerContactId != value.wearerContactId ||
            old.automaticRecognition != value.automaticRecognition) scope.launch(speakerWorker) {
            if (externalVad != null) resetTracking()
        }
        if (!value.saveSummaries) takeHistorySamples()
        onChanged()
    }

    suspend fun start(mode: SpeakerMode, onLoading: (LoadStage) -> Unit = {}) = startSession(mode, null, onLoading)
    suspend fun startExternal(mode: SpeakerMode, vad: (Long, Float) -> Unit) = startSession(mode, vad) {}

    private fun resetTracking() {
        wearerMismatchReported = false
        val glasses = externalVad != null && !backupMic
        val calibration = if (glasses && preferences.automaticRecognition) {
            preferences.glassesCalibration(profiles)
        } else null
        configureTracking(NameTracking.forModel(preferences.voiceModel(externalVad != null).id,
            useHybrid = true, glassesMode = glasses, wearerCalibration = calibration))
    }

    private suspend fun startSession(mode: SpeakerMode, vad: ((Long, Float) -> Unit)?, onLoading: (LoadStage) -> Unit): String {
        stopSession(keepEngines = vad != null && externalVad != null)
        externalVad = vad
        backupMic = false
        resetTracking()
        takeHistorySamples()
        sessionId = UUID.randomUUID().toString()
        g2Owner = null
        registry = SpeakerIdRegistry(sessionId)
        voiceTraits = VoiceTraits()
        store.clear()
        synchronized(audioLock) { recentAudio.clear() }
        synchronized(lock) {
            activities.clear(); results.clear()
            liteVoiceEvidence.clear(); liteAutoEvidence.clear()
            fullAutoEvidence.clear()
        }
        dropped = 0; asrComputeNs = 0; speakerComputeNs = 0; latestMs = 0; asrEndMs = 0; capturedSamples = 0
        nemotronNs = 0; embeddingNs = 0; vadNs = 0
        onLoading(LoadStage.SPEECH)
        withContext(asrWorker) {
            val model = preferences.asrModel
            recognizer.start(model) { when (model) {
                "t-one" -> TOneAsr(models.directory("tone"))
                "gigaam-v4" -> GigaAMV4Asr(models.directory("gigaam-v4"))
                else -> error("Неизвестная модель распознавания")
            } }.start(sessionId)
        }
        if (mode != SpeakerMode.TEXT_ONLY) onLoading(LoadStage.VOICES)
        try { withContext(speakerWorker) {
            try { configureSpeaker(mode) }
            catch (e: Exception) {
                if (e is CancellationException || vad == null || mode != SpeakerMode.FULL) throw e
                logFailure("Pipeline.g2Full", e)
                configureSpeaker(SpeakerMode.LITE)
                onError("Не удалось включить «Все собеседники». Включены «Знакомые голоса».")
            }
        } }
        catch (e: Exception) { withContext(asrWorker) { recognizer.stop() }; throw e }
        active = true
        // G2 sends 50 ms frames. Give both workers the same 1.2 s burst budget as the phone.
        asrDrops = 0
        fun queue(speech: Boolean) = if (externalVad == null) Channel<Input>(12) else
            Channel<Input>(24, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST) { reportDrop(speech) }
        val aq = queue(true).also { asrQueue = it }
        val sq = queue(false).also { speakerQueue = it }
        streamStats = ""
        asrJob = scope.launch(asrWorker) {
            val signals = SignalDetector()
            var resets = 0
            var latinFinals = 0
            var zeros = 0L
            var samples = 0L
            var peak = 0f
            val giga = asr as? GigaAMV4Asr
            val initialLoops = giga?.loopRecoveries ?: 0
            var expected: Long? = null
            try {
                for (input in aq) {
                    val chunk = input.resume(aq, expected) {
                        resets++
                        signals.reset()
                        asr?.flush()?.forEach(::acceptResult)
                        asr?.reset()
                    }
                    expected = chunk.startSample + chunk.pcm.size
                    val t = System.nanoTime()
                    if (signals.accept(chunk)) onSignal()
                    val emitted = asr?.acceptAudio(chunk).orEmpty()
                    emitted.forEach(::acceptResult)
                    latinFinals += emitted.count { row -> row.isFinal && row.text.any { it in 'a'..'z' || it in 'A'..'Z' } }
                    for (sample in chunk.pcm) {
                        if (sample == 0f) zeros++
                        peak = maxOf(peak, kotlin.math.abs(sample))
                    }
                    samples += chunk.pcm.size
                    if (samples >= 16000) {
                        streamStats = "peak16=${(peak * 32768).toInt()} zeroPct=${zeros * 100 / samples} " +
                            "gaps=$resets loops=${(giga?.loopRecoveries ?: 0) - initialLoops} latinFinals=$latinFinals"
                        samples = 0; zeros = 0; peak = 0f
                    }
                    if (emitted.isNotEmpty()) uiDirty.trySend(Unit)
                    asrEndMs = chunk.endMs
                    asrComputeNs += System.nanoTime() - t
                }
                val flushed = asr?.flush().orEmpty()
                flushed.forEach(::acceptResult)
                if (flushed.isNotEmpty()) uiDirty.trySend(Unit)
            } catch (_: CancellationException) { }
            catch (failure: Exception) {
                logFailure("Pipeline.asr", failure)
                synchronized(lock) {
                    active = false
                    aq.cancel(); sq.cancel()
                    onError("Распознавание остановлено. Остановите разговор и начните снова.")
                }
                runCatching { recognizer.stop() }.onFailure { logFailure("Pipeline.closeAsr", it) }
            }
        }
        speakerJob = scope.launch(speakerWorker) {
            try {
                for ((chunk, gap, phone) in sq) {
                    val t = System.nanoTime()
                    try {
                        if (backupMic != phone) { backupMic = phone; resetTracking() }
                        processSpeaker(chunk, gap)
                        uiDirty.trySend(Unit)
                        if (!wearerMismatchReported && wearerMismatch()) {
                            wearerMismatchReported = true
                            val msg = "Голос в очках не совпадает с выбранным владельцем. Смените владельца или перекалибруйте в Настройках."
                            onStatus(msg)
                            onError(msg)
                        }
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
            for (signal in uiDirty) {
                onChanged()
                delay(50)
            }
        }
        metricsJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (capturedSamples > 0) {
                    val rtf = metricsSnapshot().rtf
                    val audioNs = capturedSamples * (1e9 / 16000)
                    onMetrics(("RTF вычислений: %.2f · пропущено блоков: %d · буфер текста: %d" +
                        " · ASR: %.2f · Nemotron: %.2f · Голос: %.2f · VAD: %.2f").format(
                        rtf, dropped, store.allCaptions().size, asrComputeNs / audioNs,
                        nemotronNs / audioNs, embeddingNs / audioNs, vadNs / audioNs) + " $streamStats asrDrops=$asrDrops speakerDrops=${dropped - asrDrops} lagMs=${(latestMs - asrEndMs).coerceAtLeast(0)}" +
                        ((full as? NemotronFullDiarizer)?.diagnosticSummary?.let { " · $it" } ?: ""))
                }
            }
        }
        return sessionId
    }

    /** Called on the recording thread: never waits for ML or UI. */
    fun accept(chunk: AudioChunk) = accept(chunk, false)

    /** Called by one external source, never alongside microphone capture. */
    fun acceptExternal(frame: ExternalFrame, phone: Boolean = false) {
        g2Owner?.add(frame)
        frame.role?.let { role -> offerWearerHint(frame.startSample / 16, if (role == SpeakerRole.SELF) 1.0 else -1.0) }
        val pcm = FloatArray(frame.pcm.size) { frame.pcm[it] / 32768f }
        accept(AudioChunk(sessionId, frame.startSample, 16000, pcm), frame.gapBefore, phone)
    }

    private fun accept(chunk: AudioChunk, gap: Boolean, phone: Boolean = false) {
        if (!active) return
        latestMs = chunk.endMs
        capturedSamples += chunk.pcm.size
        synchronized(audioLock) {
            recentAudio.addLast(chunk)
            while (recentAudio.isNotEmpty() && chunk.endMs - recentAudio.first().startMs > 30_000) recentAudio.removeFirst()
        }
        if (asrQueue?.trySend(Input(chunk, gap))?.isSuccess != true) reportDrop(true)
        if (currentMode != SpeakerMode.TEXT_ONLY && speakerQueue?.trySend(Input(chunk, gap, phone))?.isSuccess != true) reportDrop(false)
    }
    private fun reportDrop(speech: Boolean) = synchronized(audioLock) {
        if (!active) return@synchronized
        if (speech) asrDrops++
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
        clearLiteAudio(); liteMemory.clear()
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
        if (externalVad == null || mode != SpeakerMode.LITE || full != null) releaseSpeakerEngines()
        fullBudget.reset()
        currentMode = SpeakerMode.TEXT_ONLY
        clearLiteAudio(); liteMemory.clear()
        lastLiteEvidenceMs = 0
        expectedSpeakerSample = null; matchers.clear(); liteSlots.clear(); lastFullEmbedding.clear(); currentFullSpeakers.clear()
        registry.newEpoch()
        try {
            if (mode != SpeakerMode.TEXT_ONLY) {
                val glasses = externalVad != null
                val vadFile = models.directory("silero").listFiles()?.firstOrNull { it.extension == "onnx" }
                    ?: error("Silero VAD не установлен")
                val voiceModel = preferences.voiceModel(glasses)
                embedder.start(voiceModel.id) { models.openSpeaker(voiceModel) }
                gate.start(vadFile.path) { SileroSpeechGate(vadFile) }
            }
            if (mode == SpeakerMode.FULL) {
                full = NemotronFullDiarizer(models.directory("nemotron"), models.hexagon).also { it.start(sessionId, latestMs) }
            }
            if (externalVad != null) {
                vadOffset = 0
                g2Owner = if (mode == SpeakerMode.TEXT_ONLY) null else (g2Owner ?: G2Owner(sessionId)).apply {
                    // Hybrid supplies neutral guest numbers. Do not recluster with a second identity system.
                    clusterGuests = false
                }
            }
            setOwnerOnly(mode == SpeakerMode.OWNER)
            currentMode = mode
        } catch (failure: Exception) {
            releaseSpeakerEngines()
            throw failure
        }
    }
    private fun releaseSpeakerEngines() {
        runCatching { full?.close() }.onFailure { logFailure("Pipeline.close.full", it) }; full = null
        runCatching { embedder.stop() }.onFailure { logFailure("Pipeline.close.embedding", it) }
        runCatching { gate.stop() }.onFailure { logFailure("Pipeline.close.speechGate", it) }
    }
    private var externalVad: ((Long, Float) -> Unit)? = null
    private val vadWindow = FloatArray(8000)
    private var vadOffset = 0

    private fun processSpeaker(chunk: AudioChunk, gap: Boolean = false) {
        val expected = expectedSpeakerSample
        if (gap || (expected != null && expected != chunk.startSample)) {
            vadOffset = 0
            // Never compare engine-local slots across missing audio.
            registry.newEpoch(); clearLiteAudio(); liteMemory.clear(); matchers.clear(); liteSlots.clear()
            lastLiteEvidenceMs = 0; currentFullSpeakers.clear(); lastFullEmbedding.clear()
                full?.start(sessionId, chunk.startMs)
        }
        expectedSpeakerSample = chunk.startSample + chunk.pcm.size
        if (!backupMic) externalVad?.let { report ->
            chunk.pcm.copyInto(vadWindow, vadOffset)
            vadOffset += chunk.pcm.size
            if (vadOffset == vadWindow.size) {
                val fraction = measuredVad(vadWindow)
                g2Owner?.speech(expectedSpeakerSample!!, fraction, vadWindow, ::measuredEmbedding)
                report(expectedSpeakerSample!!, fraction)
                vadOffset = 0
                vadWindow.fill(0f)
            }
        }
        when (currentMode) {
            SpeakerMode.TEXT_ONLY -> Unit
            SpeakerMode.LITE -> processLite(chunk)
            SpeakerMode.OWNER -> embedding?.let { advanceOwner(chunk, it.modelId, it.modelVersion, ::measuredEmbedding) }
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
                embedding?.let { advanceNames(chunk, it.modelId, it.modelVersion, ::measuredEmbedding) }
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
    private fun processLite(chunk: AudioChunk) = advanceLite(chunk, embedding?.modelId, embedding?.modelVersion,
        ::measuredVad, ::measuredEmbedding)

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
                if (identityRun == null || speechFraction < .8f) { matchers[id]?.reset(); null } else matchers.getOrPut(id) { ContactMatcher(MatchThresholds.forModel(embedding?.modelId ?: "campplus")) }.identify(vector,
                    embedding!!.modelId, embedding!!.modelVersion, contacts, profiles,
                    ((run.endMs - start) * speechFraction).toLong(), nowMs,
                    automaticRecognition = preferences.automaticRecognition, trace = MatchLog.full)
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
    suspend fun stop(beforeClear: () -> Unit = {}) = stopSession(false, beforeClear)
    suspend fun stopExternal() = stopSession(keepEngines = externalVad != null)

    private suspend fun stopSession(keepEngines: Boolean, beforeClear: () -> Unit = {}) {
        active = false
        asrQueue?.close(); speakerQueue?.close()
        withTimeoutOrNull(4000) { asrJob?.join(); speakerJob?.join() }
        asrJob?.cancelAndJoin(); speakerJob?.cancelAndJoin(); refreshJob?.cancelAndJoin(); metricsJob?.cancelAndJoin()
        asrQueue = null; speakerQueue = null
        withContext(asrWorker) { recognizer.stop(keepEngines) }
        withContext(speakerWorker) {
            if (currentMode == SpeakerMode.OWNER) finishOwner()
            if (currentMode == SpeakerMode.LITE) runCatching { finishLite(::measuredEmbedding) }
                .onFailure { logFailure("Pipeline.finishLite", it) }
            if (!keepEngines) releaseSpeakerEngines()
            currentMode = SpeakerMode.TEXT_ONLY
        }
        synchronized(audioLock) { recentAudio.forEach { it.pcm.fill(0f) }; recentAudio.clear() }
        synchronized(lock) { results.clear(); activities.clear() }
        if (!keepEngines) externalVad = null
        vadWindow.fill(0f); vadOffset = 0
        clearLiteAudio()
        liteMemory.clear()
        synchronized(lock) { liteVoiceEvidence.clear(); liteAutoEvidence.clear(); fullAutoEvidence.clear() }
        beforeClear()
        store.clear()
        onChanged()
    }
    override fun close() { scope.cancel(); asrWorker.close(); speakerWorker.close() }
}
