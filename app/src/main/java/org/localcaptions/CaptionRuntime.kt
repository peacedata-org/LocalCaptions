package org.localcaptions

import android.app.Application
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.localcaptions.audio.*
import org.localcaptions.devices.g2.*
import org.localcaptions.core.*
import org.localcaptions.data.*
import org.localcaptions.ml.*
import org.localcaptions.ui.*
import org.localcaptions.audio.LoadStage

internal class CaptionRuntime(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repository = ContactRepository(app)
    private val summaryRepository = SummaryRepository(repository)
    private val summaryBuffer = SummarySessionBuffer()
    private val summarizer = RussianExtractiveSummarizer(maxInputCharacters = 1_000_000)
    @Volatile private var summaryPreferenceEnabled = true
    private var conversationStartedAt: Long? = null
    private var conversationZoneId = java.time.ZoneId.systemDefault().id
    private val settings = PreferenceRepository(app)
    private val models = ModelRepository(app)
    private val capture = AudioCapture(app)
    val microphone = capture.microphone.asStateFlow()
    var debugInputWav: String? = null
    private val pipeline = CaptionPipeline(models)
    private val service = android.content.Intent(app, CaptionService::class.java)
    private val operations = Mutex()
    @Volatile private var session: G2Session? = null
    private var starting = false
    private val glassesActive get() = starting || session != null

    private fun setG2(enabled: Boolean) {
        if (enabled && !glassesActive && (state.value.listening || state.value.paused)) stop()
        scope.launch { operations.withLock {
            if (enabled == glassesActive) return@withLock
            if (!enabled) {
                app.startService(android.content.Intent(service).setAction("stop"))
                return@withLock
            }
            val current = state.value
            if (!screenVisible) return@withLock // A later onForeground retries the saved preference.
            if (current.busy) { showError("Дождитесь окончания подготовки приложения"); return@withLock }
            if (current.listening || current.paused || current.enrollment != null) {
                showError("Завершите запись перед подключением очков")
                return@withLock
            }
            update { it.copy(error = null) }
            manuallyPaused = true
            starting = true
            try { app.startForegroundService(service) }
            catch (_: RuntimeException) {
                starting = false
                showError("Не удалось запустить фоновую службу. Проверьте доступ к микрофону")
            }
        } }
    }

    inner class G2Session(val device: G2Bridge = G2Bridge()) {
        private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var receiver: Job? = null
        @Volatile var output: CaptionSink? = null
        var tracks = G2Snapshots()
        val features = G2Features()
        private val timeline = G2AudioTimeline()
        private val recovery = G2Recovery()
        @Volatile private var phoneToken: Any? = null
        private var watching: Job? = null
        @Volatile private var shuttingDown = false
        @Volatile private var blocked = true
        private var lastConversationMs = 0L
        fun blockBackup() {
            blocked = true
            if (phoneToken != null) capture.requestStop()
        }
        private fun battery() = app.getSystemService(android.os.BatteryManager::class.java)
            .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        private var charge: Int? = null
        fun status() = device.status(charge, state.value.sound)
        val input = G2Input { frame ->
            lastConversationMs = android.os.SystemClock.elapsedRealtime()
            if (!state.value.g2Audio) update { it.copy(g2Audio = true) }
            recovery.frame()
            val aligned = timeline.glasses(frame)
            reports.frame(aligned); features.add(aligned); pipeline.acceptExternal(aligned)
        }

        private suspend fun releasePhone() {
            if (phoneToken == null) return
            phoneToken = null
            withContext(NonCancellable + Dispatchers.IO) { capture.stop() }
            reports.log("fallback phone stopped", true)
            update { it.copy(phoneFallback = false, status = "Ожидание звука с очков") }
        }

        suspend fun suspendBackup() {
            recovery.suspendCapture()
            releasePhone()
        }

        private suspend fun checkInput() {
            val current = state.value
            val age = android.os.SystemClock.elapsedRealtime() - lastConversationMs
            if (!recovery.takeOver(age, current.listening, blocked || shuttingDown || session !== this || output == null ||
                    current.paused || current.busy || current.g2Stopped || current.enrollment != null ||
                    sampleWatch != null || current.dictation || phoneToken != null)) return
            val token = Any()
            phoneToken = token
            reports.log("fallback phone requested ageMs=$age", true)
            try {
                withContext(Dispatchers.IO) {
                    if (blocked || shuttingDown) return@withContext
                    capture.startBuiltIn { chunk ->
                        if (blocked || shuttingDown || phoneToken !== token) return@startBuiltIn
                        val frame = timeline.phone(chunk)
                        reports.samples(AudioChunk(chunk.sessionId, frame.startSample, 16000, chunk.pcm), ReportPart.TALK, false)
                        pipeline.acceptExternal(frame, phone = true)
                    }
                }
                if (blocked || shuttingDown) { suspendBackup(); return }
                update { it.copy(phoneFallback = true, status = "Микрофон телефона", error = null) }
            } catch (failure: Exception) {
                suspendBackup()
                if (failure is CancellationException) throw failure
                logFailure("G2.phoneFallback", failure)
                showError("Пропал звук очков. Микрофон телефона недоступен. Проверьте подключение Even.")
            }
        }

        private fun watchAudio() {
            watching?.cancel()
            watching = sessionScope.launch {
                while (isActive) {
                    delay(200)
                    if (phoneToken == null && (device.frameAgeMs() ?: Long.MAX_VALUE) >= 1200) {
                        if (state.value.g2Audio) update { it.copy(g2Audio = false) }
                        operations.withLock { checkInput() }
                    }
                }
            }
        }

        suspend fun pause(value: Boolean) {
            input.pause(value)
            if (value) { blockBackup(); suspendBackup() } else blocked = false
            update { it.copy(listening = !value && output != null, paused = value, g2Audio = false,
                status = when {
                    value -> "Субтитры на паузе · очки подключены"
                    phoneToken != null -> "Микрофон телефона"
                    output == null -> "Ожидание подключения очков"
                    else -> "Звук с очков Even G2"
                }) }
        }

        suspend fun endConversation() {
            input.pause(true)
            suspendBackup()
            synchronized(this@CaptionRuntime) {
                update { it.copy(g2Stopped = true, listening = false, paused = false, busy = true) }
                device.clear()
            }
            try {
                pipeline.stopExternal()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                logFailure("G2.stop", failure)
                showError("Не удалось полностью остановить распознавание. Переподключите очки.")
            } finally {
                pipeline.store.clear(); pipeline.takeHistorySamples()
                features.clear(); summaryBuffer.clear()
                clearTranscript { it.copy(canUndoBinding = false, busy = false, status = "Разговор завершён") }
            }
        }

        suspend fun resume() {
            if (output == null) { showError("Откройте плагин в Even"); return }
            if (state.value.g2Stopped) {
                update { it.copy(busy = true) }
                try {
                    startRecognition(state.value.dictation)
                    update { it.copy(g2Stopped = false) }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    showError("Не удалось запустить распознавание для очков")
                    return
                } finally { update { it.copy(busy = false) } }
            }
            pause(false)
        }

        private suspend fun startRecognition(dictation: Boolean) {
            timeline.reset()
            val ready = state.value
            pipeline.startExternal(ready.preferences.g2StartMode(ready.fullModeAvailable, dictation), features::vad)
            tracks = G2Snapshots()
            update { it.copy(loading = it.loading.settled(), activeMode = pipeline.effectiveMode, dictation = dictation) }
        }

        private suspend fun endExternal() {
            watching?.cancel(); watching = null
            suspendBackup()
            output = null
            if (sampleWatch != null) lostSampleLocked()
            receiver?.cancelAndJoin()
            receiver = null
            if (session == null) pipeline.stop() else pipeline.stopExternal()
            pipeline.store.clear()
            summaryBuffer.clear()
            features.clear()
            clearTranscript { it.copy(listening = false, g2Audio = false, status = "Ожидание звука с очков") }
        }

        fun start(restarted: Boolean, stop: () -> Unit) = sessionScope.launch {
            val ready = state.first { it.preferencesLoaded && !it.busy }
            if (restarted && !ready.preferences.g2Enabled) { stop(); return@launch }
            operations.withLock {
                starting = false
                manuallyPaused = true
                session = this@G2Session
                settings.update { it.copy(g2Enabled = true) }
                device.onFailure = { sessionScope.launch {
                    if (session === this@G2Session) { showError("Не удалось открыть локальный порт очков"); setG2(false) }
                } }
                device.onSent = reports::sent
                device.onDiagnostic = { reports.log(it) }
                sessionScope.launch(Dispatchers.Default) {
                    while (isActive) {
                        delay(10_000)
                        device.diagnostics()?.let { reports.log(it) }
                    }
                }
                sessionScope.launch {
                    while (isActive) {
                        charge = runCatching { battery() }.getOrNull()
                        status()
                        delay(60_000)
                    }
                }
                device.onTransportLost = {
                    reports.log("G2 transport lost", true)
                    sessionScope.launch { operations.withLock {
                        if (session === this@G2Session && sampleWatch != null) lostSampleLocked()
                        else checkInput()
                    } }
                }
                device.onControl = { control ->
                    if (control == G2Control.Stop) blockBackup()
                    if (control !is G2Control.Head) reports.log("G2 control=${control.javaClass.simpleName}")
                    val epoch = device.generation
                    if (control != G2Control.Gap) sessionScope.launch { operations.withLock session@{
                        if (session !== this@G2Session) return@session
                        if (control !is G2Control.Start) { endExternal(); return@session }
                        if (device.generation != epoch) return@session
                        val continuing = output != null && !state.value.g2Stopped &&
                            state.value.dictation == (control.mode == G2Mode.DICTATION)
                        if (continuing) {
                            if (sampleWatch != null) lostSampleLocked()
                            receiver?.cancelAndJoin()
                            timeline.reconnect()
                        } else endExternal()
                        try {
                            val stopped = state.value.g2Stopped
                            if (!stopped && !continuing) startRecognition(control.mode == G2Mode.DICTATION)
                            if (device.generation != epoch || shuttingDown) return@session
                            val gapMs = device.takeStartGapMs(epoch)
                            if (device.generation != epoch) return@session
                            output = device.sink(epoch)
                            if (!stopped) {
                                // The plugin sends the same Start on launch and on automatic retries.
                                val resume = input.paused && gapMs > 30_000L
                                pause(input.paused && !resume)
                                if (resume) reports.log("G2 autoResume absentMs=$gapMs", true)
                            }
                            val source: ExternalAudioSource = device
                            val frames = source.frames
                            if (device.generation != epoch) return@session
                            watchAudio()
                            receiver = sessionScope.launch {
                                frames.collect { frame ->
                                    if (device.generation != epoch || shuttingDown) return@collect
                                    if (phoneToken != null) operations.withLock {
                                        if (device.generation != epoch) return@collect
                                        releasePhone()
                                        update { it.copy(status = "Звук с очков Even G2") }
                                    }
                                    if (device.generation == epoch && !shuttingDown) input.accept(frame)
                                }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) {
                            endExternal()
                            showError("Не удалось запустить распознавание для очков")
                        }
                    } }
                }
                update { it.copy(g2Enabled = true, profileCounts = profileCounts(true), loading = it.loading.settled(), status = "Ожидание подключения очков") }
                device.start()
            }
        }

        fun finish(disable: Boolean, done: () -> Unit) {
            shuttingDown = true
            blockBackup()
            scope.launch {
                try {
                    operations.withLock {
                        sessionScope.cancel()
                        starting = false
                        if (disable) settings.update { it.copy(g2Enabled = false) }
                        if (session === this@G2Session) {
                            if (sampleWatch != null) lostSampleLocked()
                            session = null
                            withContext(Dispatchers.IO) { device.close() }
                            endExternal()
                            update { it.copy(g2Enabled = false, profileCounts = profileCounts(false), g2Stopped = false, paused = false, status = "Очки отключены") }
                        }
                    }
                } finally { done() }
            }
        }
    }
    private val contactRefresh = Mutex()
    private val mutable = MutableStateFlow(AppUiState(busy = true, contactsLoading = true, loading = LoadStage.BUNDLED, status = "Подготовка локальных моделей…"))
    val state: StateFlow<AppUiState> = mutable.asStateFlow()
    private val reports = SupportReports(app) { showError("Не удалось записать отчёт. Проверьте свободное место.") }
    @Volatile private var contacts = emptyList<Contact>()
    @Volatile private var profiles = emptyList<VoiceProfile>()
    @Volatile private var enrollment: EnrollmentRecorder? = null
    private var resumeAfterEnrollment = false
    private var probeTarget: String? = null
    private var probeRing = PcmRingBuffer(capacitySeconds = 6)
    private var probeTimer: Job? = null
    private var probeEvaluator: VoiceProbe? = null
    private var stopping = false
    private var activeSession: String? = null
    @Volatile private var realtimeModelKey = ""
    private fun realtimeKey(asr: String) = android.os.Build.FINGERPRINT + ":" + asr + ":" +
        models.models.filter { it.id in setOf(if (asr == "t-one") "tone" else asr, "nemotron", "campplus", "silero") }
            .joinToString(":") { "${it.id}/${it.version}" }
    @Volatile private var lastCapturedSample = 0L
    private var pauseAtMs = 0L
    private val foreground = ForegroundOwner()
    private val screenVisible get() = foreground.visible
    private val sourcePrefs = app.getSharedPreferences("audio-source", 0)
    private var manuallyPaused = sourcePrefs.getBoolean("phoneClosed", false)
    private val power = app.getSystemService(PowerManager::class.java)
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
            update { it.copy(error = "Телефон нагрелся. Остановите разговор или выберите экономный режим. Выбранные настройки не менялись.") }
        }
    }
    private var preparation: Job? = null
    private fun npu(status: NpuStatus, seconds: Long = 0) = update { it.copy(npu = NpuPreparation(status, seconds)) }

    fun prepareNpu() {
        if (preparation?.isActive == true || state.value.npu.status !in setOf(NpuStatus.NOT_READY, NpuStatus.ERROR)) return
        preparation = scope.launch { operations.withLock {
            val key = models.jitKey ?: return@withLock
            if (state.value.let { it.listening || it.paused || it.busy || it.enrollment != null }) return@withLock
            val start = android.os.SystemClock.elapsedRealtime()
            npu(NpuStatus.PREPARING)
            val timer = launch { while (isActive) { delay(1000); npu(NpuStatus.PREPARING, (android.os.SystemClock.elapsedRealtime() - start) / 1000) } }
            try {
                app.compileNpu(models, key)
                npu(NpuStatus.READY)
            } catch (e: CancellationException) { npu(NpuStatus.NOT_READY); throw e }
              catch (e: Exception) { npu(NpuStatus.ERROR) }
            finally { timer.cancel() }
        } }
    }
    fun cancelNpu() { preparation?.cancel() }

    init {
        failureReports = reports
        refreshReportState()
        scope.launch {
            state.map { ui ->
                "listening=${ui.listening} paused=${ui.paused} g2=${ui.g2Enabled} mode=${ui.activeMode} " +
                    "backup=${ui.phoneFallback} playback=${ui.devicePlayback} " +
                    "voice=${ui.preferences.voiceModel(ui.g2Enabled).id} asr=${ui.preferences.asrModel} npu=${ui.npu.status} " +
                    "dictation=${ui.dictation} calibrated=${ui.preferences.wearerProfileId != null} error=${ui.error != null}"
            }.distinctUntilChanged().collect { reports.log(it) }
        }
        scope.launch { while (isActive) {
            delay(1000)
            refreshReportState()
            if (phoneReady && !PhoneCaptionService.notificationsEnabled(app)) phoneUnavailable()
        } }
        val npuProbe = scope.launch {
            val status = withContext(Dispatchers.IO) {
                models.jitKey?.let { key ->
                    models.npuRoot.listFiles()?.filter { it.name != key }?.forEach { it.deleteRecursively() }
                    if (models.prepared(key) == null) NpuStatus.NOT_READY else NpuStatus.READY
                } ?: NpuStatus.UNSUPPORTED
            }
            npu(status)
        }
        capture.onDevices = ::refreshInputs
        capture.onRoute = { name ->
            val previous = state.value.actualInput
            update { it.copy(actualInput = name) }
            if (session == null && state.value.listening && previous != name) scope.launch {
                operations.withLock {
                    runCatching { pipeline.resetSpeakerEpoch() }.onFailure { logFailure("VM.resetEpoch", it); showError("Определение голосов после смены микрофона недоступно") }
                }
            }
        }
        capture.onLevel = { level -> update { it.copy(signalLevel = level,
            enrollment = it.enrollment?.takeIf { e -> e.recording && e.isProbe }?.copy(signalLevel = level) ?: it.enrollment) } }
        capture.onError = { message -> reports.log("audio capture error", true); update { it.copy(error = message) } }
        capture.onBluetoothFallback = { preference { it.copy(preferredInputId = capture.builtInId(), preferBuiltInInput = true) } }
        capture.onInterrupted = { message ->
            if (state.value.listening) pause(message)
            else if (state.value.enrollment?.recording == true) { showError(message); stopEnrollment() }
        }
        pipeline.onError = { message -> reports.log("pipeline error: $message", true); update { it.copy(error = message) } }
        pipeline.onModeChanged = { mode ->
            update { it.copy(activeMode = mode) }
            if (session == null) preference { if (it.autoFull) it else it.copy(speakerMode = mode) }
        }
        pipeline.onFullRealtime = { healthy ->
            val key = realtimeModelKey
            if (session == null) preference { it.copy(fullRealtimeResults = it.fullRealtimeResults + (if (healthy) "+$key" else "-$key")) }
        }
        pipeline.onStatus = { message -> update { it.copy(status = message) } }
        var signalTimeout: Job? = null
        pipeline.onSignal = {
            scope.launch {
                if (!state.value.listening || state.value.enrollment != null) return@launch
                signalTimeout?.cancel()
                update { it.copy(sound = "Писк") }
                session?.status()
                signalTimeout = scope.launch {
                    delay(2000)
                    update { it.copy(sound = null) }
                    session?.status()
                }
            }
        }
        pipeline.onMetrics = { metrics ->
            val summary = metrics + " · thermal: ${power.currentThermalStatus}"
            val last = state.value.captions.lastOrNull()
            reports.log("$summary g2AgeMs=${session?.device?.frameAgeMs()} endMs=${last?.endMs} " +
                "self=${last?.isSelf} known=${last?.contactId != null} uncertain=${last?.uncertain} overlap=${last?.overlap}")
            update { it.copy(diagnosticSummary = summary) }
        }
        val changes = Channel<Unit>(Channel.CONFLATED)
        pipeline.onChanged = { changes.trySend(Unit) }
        scope.launch(Dispatchers.Default) {
            for (change in changes) {
                refreshCaptions()
                delay(100)
            }
        }
        power.addThermalStatusListener(app.mainExecutor, thermalListener)
        scope.launch {
            npuProbe.join()
            settings.preferences.collect { prefs ->
                summaryPreferenceEnabled = prefs.saveSummaries
                setSummaryEnabled(prefs.saveSummaries)
                // Persisted Android device IDs may change after reconnect/reboot. Revalidate each launch.
                val actualPrefs = if (prefs.preferBuiltInInput) prefs.copy(preferredInputId = capture.builtInId()) else prefs
                pipeline.updatePreferences(actualPrefs)
                update { it.copy(preferences = actualPrefs, preferencesLoaded = true,
                    profileCounts = profileCounts(it.g2Enabled, actualPrefs)) }
            }
        }
        scope.launch {
            settings.preferences.map { it.textRetention to it.voiceRetention }.distinctUntilChanged().collectLatest { (texts, voices) ->
                while (isActive) {
                    runCatching { summaryRepository.purge(AppPreferences(textRetention = texts, voiceRetention = voices)) }
                        .onFailure { if (it !is CancellationException) showError("Не удалось очистить историю") }
                    delay(3_600_000)
                }
            }
        }
        scope.launch {
            summaryRepository.summaries.onStart { summaryRepository.purge(settings.preferences.first()) }.catch { logFailure("VM.summaries", it)
                showError("Не удалось открыть защищённую историю разговоров")
            }.collect { summaries -> update { it.copy(summaries = summaries) } }
        }
        scope.launch {
            repository.contactChanges.onEach { refreshContacts() }.catch { logFailure("VM.contacts", it)
                update { it.copy(contactsLoading = false, error = "Не удалось открыть защищённые контакты. Данные не отправляются в сеть.") }
            }.collect()
        }
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { models.installBundled { message -> update { it.copy(status = message) } } }
            }.onFailure { logFailure("VM.installBundled", it); update { it.copy(error = "Не удалось подготовить модели. Проверьте свободное место и переустановите пакет моделей.") } }
            refreshModels()
            refreshInputs()
            update { it.copy(busy = false, loading = if (it.error == null) LoadStage.STARTING else null, status = "Готово к разговору · всё на телефоне") }
        }
    }
    // Serialize the read as well as publication: a late Room notification cannot restore an older snapshot.
    private suspend fun refreshContacts() = contactRefresh.withLock {
        val (c, p) = repository.snapshot()
        pipeline.updateContacts(c, p)
        contacts = c; profiles = p
        update { it.copy(contactsLoading = false, contacts = c, profileCounts = profileCounts(it.g2Enabled)) }
    }
    private fun profileCounts(glasses: Boolean, prefs: AppPreferences = state.value.preferences): Map<String, Int> {
        val model = prefs.voiceModel(glasses)
        return profiles.filter { it.modelId == model.id && it.modelVersion == model.version }
            .groupingBy { it.contactId }.eachCount()
    }

    private fun selectG2VoiceModel(model: VoiceModel) { scope.launch { operations.withLock {
        val current = state.value
        if (!current.canChooseG2VoiceModel || current.preferences.g2VoiceModel == model) return@withLock
        if (!models.isInstalled(model.id)) { showError("Модель ${model.label} не установлена"); return@withLock }
        try {
            settings.selectG2Model(model)
            // Do not let a queued start use the previous engine or calibration.
            withTimeoutOrNull(5_000) { state.first { it.preferences.g2VoiceModel == model } }
                ?: showError("Не удалось подтвердить смену модели. Проверьте настройки.")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            showError("Не удалось сохранить выбор модели голоса")
        }
    } } }
    private fun update(transform: (AppUiState) -> AppUiState) { mutable.update(transform) }
    fun showError(message: String) = update { it.copy(error = message, loading = it.loading.settled()) }
    private fun preference(transform: (AppPreferences) -> AppPreferences) { scope.launch { settings.update(transform) } }
    private var preview: Job? = null
    fun logDeviceEvent(event: String) = reports.log(event)

    private fun previewReport(minutes: Int) {
        preview?.cancel()
        update { it.copy(reportPreviewMinutes = 0, reportCounts = emptyMap()) }
        preview = scope.launch {
            try {
                val counts = reports.counts(minutes)
                ensureActive()
                update { it.copy(reportPreviewMinutes = minutes, reportCounts = counts) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                update { it.copy(reportPreviewMinutes = minutes) }
                showError("Не удалось проверить записи для отчёта.")
            }
        }
    }

    private fun notificationsVisible(): Boolean {
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CaptionService.CHANNEL)?.importance != android.app.NotificationManager.IMPORTANCE_NONE
    }
    fun enableBackgroundReport() {
        if (!notificationsVisible()) { showError("Для записи в фоне разрешите уведомления «Субтитры»."); return }
        reports.enable(true, background = true)
        refreshReportState()
    }
    private fun refreshReportState() {
        val ui = state.value
        val enabled = reports.enabled
        val background = enabled && reports.backgroundEnabled && notificationsVisible()
        reports.backgroundActive = background && session != null && ui.g2Enabled && ui.listening && !ui.paused &&
            !ui.g2Stopped && ui.enrollment == null && !ui.devicePlayback
        if (ui.reportRecording != enabled || ui.reportBackground != background)
            update { it.copy(reportRecording = enabled, reportBackground = background) }
    }

    suspend fun report(minutes: Int, parts: Set<ReportPart>): android.content.Intent? {
        if (state.value.reportBusy || parts.isEmpty()) return null
        update { it.copy(reportBusy = true) }
        return try {
            if (ReportPart.LOG in parts) session?.device?.diagnostics()?.let { reports.log(it) }
            reports.share(minutes, parts).also { if (it == null) showError("За это время нет выбранных записей.") }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logFailure("Report.export", e); showError("Не удалось собрать отчёт. Выберите меньший период."); null
        } finally { update { it.copy(reportBusy = false) } }
    }

    fun actions(requestMicrophone: (() -> Unit) -> Unit): AppActions = AppActions(
        onReportPreview = ::previewReport,
        onReportRecording = { enabled -> reports.enable(enabled); refreshReportState() },
        onClearReport = { scope.launch {
            if (state.value.reportBusy) return@launch
            preview?.cancel()
            reports.backgroundActive = false
            update { it.copy(reportBusy = true, reportRecording = false, reportBackground = false, reportCounts = emptyMap(), reportPreviewMinutes = 0) }
            try { reports.clear() } catch (e: Exception) {
                if (e is CancellationException) throw e
                showError("Не удалось удалить записи отчёта.")
            } finally { update { it.copy(reportBusy = false) } }
        } },
        g2FrameAgeMs = { session?.device?.frameAgeMs() },
        onG2 = { enabled -> if (enabled) requestMicrophone { setG2(true) } else setG2(false) },
        onDictation = { enabled -> update { it.copy(dictation = enabled) }; refreshCaptions() },
        onStart = { manuallyPaused = false; if (BuildConfig.DEBUG && debugInputWav != null) start() else requestMicrophone { start() } }, onStop = { manuallyPaused = true; stop() },
        onPause = { manuallyPaused = true; pause(null) },
        onMode = ::mode,
        onAutoFull = { enabled -> preference { it.copy(autoFull = enabled) } },
        onTextSize = { size -> preference { it.copy(textSizeSp = size) } },
        onTheme = { theme -> preference { it.copy(theme = theme) } },
        onMuteVoice = { id -> update { it.copy(mutedVoices = if (id in it.mutedVoices) it.mutedVoices - id else it.mutedVoices + id) } },
        onAutomaticRecognition = { enabled -> preference { it.copy(automaticRecognition = enabled) } },
        onFinishOnboarding = { preference { it.copy(onboardingComplete = true) } },
        onPrepareNpu = ::prepareNpu, onCancelNpu = ::cancelNpu,
        onKeepScreenOn = { enabled -> preference { it.copy(keepScreenOn = enabled) } },
        onTextRetention = { period -> preference { it.copy(textRetention = period) } },
        onVoiceRetention = { period -> preference { it.copy(voiceRetention = period) } },
        transcript = summaryRepository::transcript,
        onHistoryBind = { id, speaker, contact, create -> scope.launch { operations.withLock {
            runCatching { summaryRepository.bind(id, speaker, contact, create, state.value.preferences) }
                .onFailure { showError("Не удалось подписать голос") }
        } } },
        onSaveSummaries = { enabled ->
            // Destroy the volatile text immediately when disabled, without waiting for DataStore IO.
            summaryPreferenceEnabled = enabled
            setSummaryEnabled(enabled)
            preference { it.copy(saveSummaries = enabled) }
        },
        onDeleteSummary = { id -> scope.launch { operations.withLock {
            runCatching { summaryRepository.delete(id) }.onFailure { logFailure("VM.deleteSummary", it); showError("Не удалось удалить итог разговора") }
        } } },
        onDeleteAllSummaries = { scope.launch { operations.withLock {
            runCatching { summaryRepository.deleteAll() }.onFailure { logFailure("VM.deleteAllSummaries", it); showError("Не удалось очистить историю итогов") }
        } } },
        onInput = ::selectInput, onRefreshInputs = ::refreshInputs,
        onAsrModel = ::asrModel,
        onSaveContact = { contact -> scope.launch {
            runCatching { repository.upsert(contact.copy(updatedAt = System.currentTimeMillis())) }
                .onFailure { logFailure("VM.saveContact", it); showError("Не удалось сохранить контакт") }
        } },
        onCreateSpeakerContact = { speaker, contact, remember -> scope.launch {
            if (isOwnVoice(speaker)) return@launch
            runCatching {
                val id = repository.upsert(contact)
                bindSpeaker(speaker, id)
                if (remember) rememberSpeaker(speaker, id)
            }.onFailure { logFailure("VM.createSpeakerContact", it); showError("Не удалось назначить новый контакт") }
        } },
        onClearProfiles = { id -> scope.launch { operations.withLock {
            if (state.value.enrollment?.contactId == id) discardEnrollmentLocked()
            runCatching { repository.clearProfiles(id) }.onFailure { showError("Не удалось удалить голосовые образцы") }
        } } },
        onDeleteContact = { id -> scope.launch { operations.withLock {
            if (state.value.enrollment?.contactId == id) discardEnrollmentLocked()
            runCatching {
                repository.delete(id); summaryBuffer.deleteContact(id); pipeline.deleteContact(id)
                settings.forgetWearer(id)
            }.onFailure { logFailure("VM.deleteContact", it); showError("Не удалось удалить контакт") }
        } } },
        onSaveAndEnroll = { contact -> scope.launch {
            val onboarding = !state.value.preferences.onboardingComplete
            if (onboarding) update { it.copy(busy = true) }
            val result = try { runCatching { repository.upsert(contact) } }
                finally { if (onboarding) update { it.copy(busy = false) } }
            result.onSuccess { id -> requestMicrophone { startEnrollment(id) } }
                .onFailure { logFailure("VM.saveContact", it); showError("Не удалось сохранить контакт") }
        } },
        onStartEnrollment = { id -> requestMicrophone { startEnrollment(id) } },
        onStopEnrollment = ::stopEnrollment,
        onFinishEnrollment = { scope.launch { operations.withLock { enrollment?.finishEarly() } } },
        onRetryPhrase = { scope.launch { operations.withLock { enrollment?.retryPhrase() } } },
        onCancelEnrollment = ::cancelEnrollment,
        onTestVoice = { id -> requestMicrophone { testVoice(id) } },
        onG2VoiceModel = ::selectG2VoiceModel,
        onWearerContact = { id -> preference { it.selectWearer(id) } },
        onCalibrateWearer = { startEnrollment(null) },
        onClearWearerCalibration = { scope.launch { operations.withLock {
            val id = state.value.preferences.wearerProfileId
            runCatching {
                if (id?.startsWith("g2:") == true) repository.deleteProfile(id)
                settings.update { it.copy(wearerRmsDb = null, wearerProfileId = null) }
            }.onFailure { showError("Не удалось сбросить калибровку") }
        } } },
        onBindSpeaker = ::bindSpeaker,
        onRememberSpeaker = { speaker, contact -> rememberSpeaker(speaker, contact) },
        onUndoBinding = { summaryBuffer.undoBinding(); pipeline.undo() },
        onInstallModel = { _ -> installModels() },
        onCancelInstall = { _ -> showError("Модели уже входят в APK. Локальная проверка целостности завершится автоматически.") },
        onDismissError = { update { it.copy(error = null) } },
    )
    private fun refreshModels() {
        val tone = models.isInstalled("tone"); val camp = models.isInstalled("campplus"); val full = models.isInstalled("nemotron")
        val giga = models.isInstalled("gigaam-v4")
        val redim = UiModel(ReDimNet2Embedding.MODEL_ID, "ReDimNet2-B3 · G2",
            "Проверка голосов с очков", "Отдельные образцы для очков. На телефоне используется CAM++.",
            models.isInstalled(ReDimNet2Embedding.MODEL_ID))
        update { it.copy(liteModeAvailable = camp, fullModeAvailable = full,
            models = listOf(
                redim,
                UiModel("t-one", "T-one · русский", "Потоковые субтитры", "Локальная ONNX-модель, 8 кГц. Входит в APK; сегментные отметки времени приблизительные.", tone, selectableAsr = true),
                UiModel("campplus", "CAM++", "Знакомые голоса", "Голосовые векторы локально. Пороги требуют проверки на ваших голосах.", camp),
                UiModel("nemotron", "Nemotron · FULL", "До 8 собеседников", "LiteRT GPU FP32, low-latency, AOSC/FIFO. Совместимость и скорость проверяются на телефоне.", full),
                UiModel("gigaam-v4", "GigaAM-v4 · русский/английский", "Потоковое распознавание речи",
                    "ONNX CPU · шаг 160 мс. Проверка на этом телефоне продолжается; сравнение качества с T-one пока не завершено.",
                    giga, selectableAsr = true),
            )) }
    }
    private fun installModels() { scope.launch { operations.withLock {
        update { it.copy(busy = true, loading = LoadStage.BUNDLED) }
        runCatching { withContext(Dispatchers.IO) { models.installBundled() } }.onFailure { logFailure("VM.installModels", it); showError("Не удалось установить модели") }
        refreshModels(); update { it.copy(busy = false, loading = null) }
    } } }
    private fun refreshInputs() {
        val inputs = capture.inputs().map { UiAudioInput(it.id, it.name, it.detail, bluetooth = it.bluetooth) }
        update { it.copy(inputs = inputs) }
    }
    private fun asrModel(id: String) { scope.launch { operations.withLock {
        if (state.value.listening || state.value.paused) {
            showError("Завершите разговор перед сменой модели распознавания")
            return@withLock
        }
        if (id !in setOf("t-one", "gigaam-v4")) { showError("Эта модель распознавания недоступна"); return@withLock }
        val catalogId = if (id == "t-one") "tone" else "gigaam-v4"
        if (!models.isInstalled(catalogId)) { showError("Сначала установите и проверьте выбранную модель распознавания"); return@withLock }
        settings.update { it.copy(asrModel = id) }
    } } }
    private fun isOwnVoice(speaker: String) = speaker == G2Owner.SELF ||
        state.value.captions.lastOrNull { it.speakerId == speaker }?.isSelf == true

    private fun bindSpeaker(speaker: String, contact: String?) {
        if (isOwnVoice(speaker)) return
        summaryBuffer.bindManual(speaker, contact); pipeline.bind(speaker, contact)
    }
    // Captions are computed off the main thread. Publishing and clearing share this short lock, so a result
    // that outlived its conversation reaches neither the screen, the glasses nor the report.
    private val publication = Any()
    private fun clearTranscript(then: (AppUiState) -> AppUiState) = synchronized(publication) {
        update { then(it.clearConversation()) }
    }
    /** Test seam: captions are computed and not yet published. */
    internal var beforePublication: () -> Unit = {}
    @Synchronized private fun refreshCaptions() {
        recordSummaryCaptions()
        val byId = contacts.associateBy { it.id }
        val glasses = session
        val current = state.value
        val dictation = glasses != null && current.dictation
        if (glasses != null && (current.paused || current.g2Stopped)) return
        val visible = pipeline.visibleCaptions(conversation = glasses != null && !dictation).mapNotNull { caption ->
            val contact = byId[caption.contactId]
            if (glasses != null && dictation &&
                (caption.speakerId != G2Owner.SELF || !hasCaptionSpeaker(caption.speakerId, caption.uncertain, caption.overlap) ||
                    caption.detectedSpeakerIds.size > 1 || caption.speakerId?.let(pipeline.store::binding)?.source == BindingSource.MANUAL ||
                    !glasses.features.voiced(caption.startMs, caption.endMs))) return@mapNotNull null
            val owner = if (glasses != null) caption.speakerId == G2Owner.SELF else contact?.isSelf == true
            val name = if (owner) "Я" else contact?.name ?: caption.speakerId?.let(pipeline::speakerName)
                ?: if (glasses != null) "Собеседник" else "Речь"
            UiCaption(caption.id, caption.speakerId, name, caption.text, caption.isFinal, caption.overlap, caption.uncertain,
                "%02d:%02d".format(caption.startMs / 60_000, caption.startMs / 1000 % 60), contactId = contact?.id,
                startMs = caption.startMs, endMs = caption.endMs, isSelf = owner)
        }
        beforePublication()
        synchronized(publication) {
            if (state.value.conversation != current.conversation) return
            if (current.reportRecording && current.listening && !current.devicePlayback && current.enrollment == null &&
                (reports.foreground || reports.backgroundActive) && current.captions != visible) {
                phoneTextChanges(current.captions, visible)?.let(reports::text)
            }
            glasses?.output?.let { sink ->
                val muted = visible.mapNotNull { caption ->
                    val contact = byId[caption.contactId]
                    caption.speakerId?.takeIf { id ->
                        if (contact != null) contact.type == ContactType.EXCLUDED else id in state.value.mutedVoices
                    }
                }.toSet()
                sink.publish(glasses.tracks.build(visible, muted, ownerOnly = current.activeMode == SpeakerMode.OWNER) {
                    glasses.features.direction(it.startMs, it.endMs)
                })
            }
            update {
                if (it.conversation != current.conversation) it
                else it.copy(captions = visible, canUndoBinding = pipeline.store.canUndo)
            }
        }
    }
    private fun recordSummaryCaptions() = synchronized(summaryBuffer) {
        summaryBuffer.record(pipeline.store.summarySnapshot(), pipeline::speakerName)
    }
    private fun setSummaryEnabled(enabled: Boolean) = synchronized(summaryBuffer) {
        recordSummaryCaptions()
        summaryBuffer.setEnabled(enabled)
    }
    private var playback: PlaybackSource? = null
    // Keep auto-start disarmed even if Android kills the process during consent or capture.
    val blockAutoMic get() = sourcePrefs.getBoolean("playback", false)
    fun preparePlayback(): Boolean {
        val current = state.value
        if (glassesActive || current.preferences.g2Enabled || current.busy || current.enrollment != null ||
            playback != null || stopping) {
            showError("Сначала отключите очки и завершите текущую запись.")
            return false
        }
        manuallyPaused = true
        sourcePrefs.edit().putBoolean("playback", true).apply()
        if (!current.devicePlayback && (current.listening || current.paused)) stop()
        return true
    }
    // The last Activity may already be gone. Keep the runtime alive through pipeline teardown.
    fun releaseServiceLease() { scope.launch { operations.withLock { captions.release() } } }
    fun startPlayback(input: PlaybackSource) = start(media = input)
    fun interruptPlayback(input: PlaybackSource) {
        if (playback === input) stop()
    }
    private suspend fun finishPlayback() {
        val input = playback ?: return
        playback = null
        input.finish()
    }
    fun autoStart() {
        if (state.value.preferences.g2Enabled) setG2(true)
        else if (!manuallyPaused && !blockAutoMic) start(automatic = true)
    }
    var phoneRequest: String? = null
        private set
    var phoneReady: Boolean
        get() = state.value.phoneBackground
        set(value) = update { it.copy(phoneBackground = value) }

    fun startPhone(activity: MainActivity) {
        val current = state.value
        if (!screenVisible || !current.listening || current.busy || current.paused || stopping || manuallyPaused ||
            glassesActive || current.preferences.g2Enabled || playback != null || current.devicePlayback || current.enrollment != null ||
            phoneRequest != null || debugInputWav != null) return
        runCatching {
            check(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
            check(PhoneCaptionService.prepareChannel(app))
            phoneRequest = java.util.UUID.randomUUID().toString()
            // Started while visible; service promotes itself before backgrounding is allowed.
            checkNotNull(activity.startService(android.content.Intent(activity, PhoneCaptionService::class.java)
                .putExtra("session", phoneRequest)))
        }.onFailure { phoneUnavailable() }
    }

    fun closePhone(id: String) {
        if (phoneRequest != id) return
        manuallyPaused = true
        // The service may own the last runtime lease when the notification is dismissed.
        sourcePrefs.edit().putBoolean("phoneClosed", true).apply()
        stop()
    }

    fun pausePhone(id: String) {
        if (phoneRequest != id) return
        manuallyPaused = true
        pause(null)
    }

    fun releasePhoneService() {
        if (phoneRequest == null) return
        phoneRequest = null
        phoneReady = false
        app.stopService(android.content.Intent(app, PhoneCaptionService::class.java))
    }

    fun phoneUnavailable() {
        releasePhoneService()
        if (!screenVisible) { manuallyPaused = true; pause(null) }
        showError("Разговор доступен только на экране приложения. Для работы в фоне разрешите уведомления «Разговор с микрофона».")
    }

    private fun start(automatic: Boolean = false, media: PlaybackSource? = null) { scope.launch { operations.withLock {
        if (media != null) {
            val current = state.value
            if (glassesActive || !current.canStartPlayback() || stopping || !blockAutoMic) {
                showError("Не удалось переключить источник. Повторите запрос звука устройства.")
                media.finish()
                return@withLock
            }
            playback = media
            manuallyPaused = true
        } else if (state.value.devicePlayback || (automatic && blockAutoMic)) return@withLock
        if (glassesActive) {
            if (!automatic && state.value.enrollment == null) session?.resume()
            return@withLock
        }
        if (media == null) {
            if (!screenVisible || (automatic && manuallyPaused) || state.value.listening || state.value.busy || state.value.enrollment != null) return@withLock
            sourcePrefs.edit().remove("playback").remove("phoneClosed").apply()
        }
        update { it.copy(busy = true, error = null, loading = LoadStage.CAPTURE, status = "Запуск моделей…") }
        try {
            val chosenAsr = state.value.preferences.asrModel
            check(models.isInstalled(if (chosenAsr == "gigaam-v4") "gigaam-v4" else "tone")) { "Выбранная модель распознавания не установлена" }
            val key = realtimeKey(chosenAsr)
            val mode = state.value.preferences.startMode(key, state.value.fullModeAvailable)
            val session: String
            val startSample: Long
            val resuming = state.value.paused && activeSession != null
            if (resuming) {
                session = activeSession!!
                startSample = lastCapturedSample + (android.os.SystemClock.elapsedRealtime() - pauseAtMs).coerceAtLeast(0) * 16
            } else {
                summaryBuffer.clear()
                conversationStartedAt = null
                realtimeModelKey = key
                session = pipeline.start(mode) { stage -> update { it.copy(loading = stage) } }
                update { it.copy(activeMode = pipeline.effectiveMode) }
                activeSession = session
                lastCapturedSample = 0
                startSample = 0
            }
            val onChunk: (AudioChunk) -> Unit = { chunk ->
                lastCapturedSample = chunk.startSample + chunk.pcm.size
                if (media == null && reports.foreground) reports.samples(chunk, ReportPart.TALK, false)
                pipeline.accept(chunk)
            }
            val wav = if (BuildConfig.DEBUG) debugInputWav else null
            update { it.copy(loading = LoadStage.CAPTURE) }
            if (media != null) media.start(session, startSample, onChunk)
            else withContext(Dispatchers.IO) {
                check(screenVisible) { "Откройте экран приложения перед началом записи" }
                if (wav != null) capture.startDebugWav(session, wav, startSample, onChunk)
                else capture.startAt(session, validInput(), startSample, onChunk)
            }
            check(media != null || screenVisible) { "Разговор прерван при открытии микрофона" }
            if (!resuming) {
                conversationStartedAt = System.currentTimeMillis()
                conversationZoneId = java.time.ZoneId.systemDefault().id
                summaryBuffer.begin(summaryPreferenceEnabled)
                recordSummaryCaptions()
            }
            update { it.copy(listening = true, paused = false, busy = false, loading = null, startedAt = conversationStartedAt,
                devicePlayback = media != null, status = if (media != null) "Звук устройства" else "Идёт разговор") }
        } catch (failure: Exception) { logFailure("VM.start", failure);
            withContext(Dispatchers.IO) { capture.stop() }
            if (!state.value.paused) {
                summaryBuffer.clear(); conversationStartedAt = null
                pipeline.stop(); activeSession = null
            }
            update { it.copy(listening = false, busy = false, loading = null, status = "Не удалось начать разговор",
                error = if (media != null) "Не удалось запустить звук устройства. Повторите запрос."
                    else "Не удалось запустить выбранный режим. Проверьте микрофон; для FULL попробуйте LITE или «Только текст».") }
        } finally {
            if (media != null && !state.value.listening) finishPlayback()
        }
    } } }
    private fun validInput(): Int? {
        val id = state.value.preferences.preferredInputId
        if (state.value.preferences.preferBuiltInInput) return checkNotNull(capture.builtInId()) {
            "Встроенный микрофон недоступен. Выберите аудиовход явно."
        }
        val bluetooth = capture.inputs().any { it.id == id && it.bluetooth }
        if (bluetooth && (!state.value.preferences.bluetoothInputAccepted ||
                app.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            showError("Выберите Bluetooth-микрофон в настройках и подтвердите доступ. Используется микрофон телефона.")
            return checkNotNull(capture.builtInId())
        }
        return if (id != null && capture.inputs().none { it.id == id }) {
            showError("Выбранный микрофон недоступен. Запрошен встроенный микрофон телефона; проверьте фактический вход.")
            checkNotNull(capture.builtInId()) { "Встроенный микрофон недоступен. Выберите аудиовход явно." }
        } else id
    }
    fun stop() {
        if (glassesActive) {
            session?.blockBackup()
            scope.launch { operations.withLock { if (state.value.enrollment == null) session?.endConversation() } }
            return
        }
        if (stopping) return; stopping = true
        val endedAt = System.currentTimeMillis()
        capture.requestStop()
        releasePhoneService()
        scope.launch { operations.withLock {
            if (playback != null || state.value.devicePlayback) manuallyPaused = true
            val startedAt = conversationStartedAt
            var enginesStopped = false
            var savedSummary = false
            update { it.copy(busy = true, status = "Завершение разговора…") }
            try {
                withContext(Dispatchers.IO) { capture.stop() }
                finishPlayback()
                pipeline.stop(::recordSummaryCaptions)
                enginesStopped = true
                if (activeSession != null && startedAt != null && summaryPreferenceEnabled) {
                    val input = summaryBuffer.snapshot(contacts)
                    if (input.utterances.isNotEmpty()) {
                        update { it.copy(savingSummary = true, status = "Сохраняем разговор…") }
                        val summary = withContext(Dispatchers.Default) {
                            // The preview contains words, not names which could go stale after a correction.
                            val end = maxOf(endedAt, startedAt)
                            val excerpt = summarizer.summarize(input.utterances.map { it.copy(speakerName = null) },
                                startedAt, end, conversationZoneId, input.coverageNote)
                            excerpt?.copy(sourceKind = SummarySourceKind.TRANSCRIPT) ?: ConversationSummary(
                                startedAt = startedAt, endedAt = end, zoneId = conversationZoneId, title = "Разговор",
                                body = input.utterances.first().text.take(180), sourceKind = SummarySourceKind.TRANSCRIPT,
                                engine = "transcript-v1", coverageNote = input.coverageNote)
                        }
                        if (summaryPreferenceEnabled) {
                            summaryRepository.saveConversation(summary, input.utterances, pipeline.takeHistorySamples(), state.value.preferences)
                            savedSummary = true
                        }
                    }
                }
            } catch (failure: Exception) { logFailure("VM.stop", failure);
                pipeline.store.clear()
                showError(if (enginesStopped) "Разговор завершён, но итог не сохранён. История предыдущих разговоров доступна."
                    else "При завершении записи возникла ошибка. Текст очищен; если микрофон недоступен, перезапустите приложение.")
            } finally {
                pipeline.takeHistorySamples()
                summaryBuffer.clear()
                conversationStartedAt = null
                activeSession = null
                clearTranscript { it.copy(listening = false, paused = false, busy = false, savingSummary = false, devicePlayback = false,
                    signalLevel = 0f,
                    status = if (savedSummary) "Разговор завершён · текст сохранён в истории" else "Разговор завершён · текст очищен") }
                stopping = false
            }
        } }
    }
    private fun mode(mode: SpeakerMode) { scope.launch { operations.withLock {
        if (glassesActive && state.value.dictation && mode == SpeakerMode.TEXT_ONLY) {
            showError("Для диктовки нужно определение голоса. Сначала выберите «Разговор».")
            return@withLock
        }
        if (state.value.enrollment != null) { showError("Сначала завершите запись голосового образца"); return@withLock }
        val old = if (state.value.listening || state.value.paused) pipeline.effectiveMode else state.value.preferences.speakerMode
        if (old == mode && state.value.preferences.speakerMode == mode && !state.value.preferences.autoFull) return@withLock
        update { it.copy(busy = true, error = null, status = "Переключение режима…") }
        try {
            if (old != mode && (state.value.listening || state.value.paused)) pipeline.switchMode(mode)
            settings.update { it.copy(speakerMode = mode, autoFull = false) }
            update { it.copy(status = if (it.listening) "Идёт разговор · обработка на телефоне" else "Готово к разговору") }
        } catch (failure: Exception) { logFailure("VM.mode", failure)
            update { it.copy(error = failure.message ?: "Не удалось переключить режим",
                status = if (pipeline.effectiveMode == SpeakerMode.TEXT_ONLY) "Текст работает · определение голосов недоступно" else "Предыдущий режим восстановлен") }
            if (!glassesActive) settings.update { it.copy(speakerMode = pipeline.effectiveMode) }
        } finally { update { it.copy(busy = false) } }
    } } }
    private fun selectInput(id: Int?) { scope.launch { operations.withLock {
        if (glassesActive) return@withLock
        if (state.value.enrollment?.recording == true) { showError("Сначала завершите запись образца"); return@withLock }
        if (id != null && capture.inputs().none { it.id == id }) { showError("Микрофон недоступен"); return@withLock }
        val bluetooth = capture.inputs().any { it.id == id && it.bluetooth }
        val switching = state.value.listening
        if (switching) update { it.copy(loading = LoadStage.CAPTURE) }
        try { withContext(Dispatchers.IO) { capture.selectInput(id) } }
        catch (failure: Exception) {
            logFailure("VM.selectInput", failure)
            if (state.value.listening) pause("Не удалось переключить микрофон. Выберите другой вход и продолжите разговор.")
            else showError("Не удалось переключить микрофон")
            return@withLock
        }
        finally { if (switching) update { it.copy(loading = null) } }
        settings.update { it.copy(preferredInputId = id, preferBuiltInInput = id != null && id == capture.builtInId(),
            bluetoothInputAccepted = it.bluetoothInputAccepted || bluetooth) }
        // Engine epoch resets on the next verified route if needed.
    } } }
    private var sampleWatch: Job? = null
    private fun sampleReady(): Boolean {
        if (!glassesActive) return true
        val g2 = session
        if (g2?.output != null && (g2.device.frameAgeMs() ?: Long.MAX_VALUE) < 1500) return true
        showError("Нет звука с очков. Откройте плагин в Even и проверьте микрофон.")
        return false
    }

    private suspend fun startSampleLocked(part: ReportPart, accept: (AudioChunk) -> Unit) {
        check(screenVisible)
        val g2 = session
        fun deliver(chunk: AudioChunk) {
            reports.samples(chunk, part, g2 != null)
            accept(chunk)
        }
        reports.log("sample start $part glasses=${g2 != null}", true)
        if (g2 == null) {
            check(!starting)
            capture.start("sample-${java.util.UUID.randomUUID()}", validInput()) { chunk ->
                try { deliver(chunk) } finally { chunk.pcm.fill(0f) }
            }
            return
        }
        g2.suspendBackup()
        g2.input.sample(::deliver)
        sampleWatch = scope.launch {
            while (isActive) {
                delay(500)
                if ((g2.device.frameAgeMs() ?: Long.MAX_VALUE) > 2000) {
                    operations.withLock {
                        if (sampleWatch === coroutineContext.job) {
                            sampleWatch = null
                            lostSampleLocked()
                        }
                    }
                    break
                }
            }
        }
    }

    private suspend fun lostSampleLocked() {
        discardEnrollmentLocked()
        showError("Запись прервана: пропал звук с очков. Проверьте подключение и повторите запись.")
    }

    private suspend fun stopSampleLocked() {
        sampleWatch?.cancel(); sampleWatch = null
        reports.log("sample stop", true)
        val g2 = session
        if (g2 != null) g2.input.sample(null) else withContext(Dispatchers.IO) { capture.stop() }
    }

    /** A null contact requests a short calibration for the selected glasses wearer. */
    private fun startEnrollment(id: String?) { scope.launch { operations.withLock {
        if (!sampleReady()) return@withLock
        val owner = if (id == null) {
            if (session == null) { showError("Подключите очки и откройте плагин в Even"); return@withLock }
            val selected = state.value.preferences.wearerContactId
            if (selected == null) contacts.firstOrNull { it.isSelf } ?: Contact.self("Я")
            else contacts.firstOrNull { it.id == selected } ?: run { showError("Выберите владельца очков"); return@withLock }
        } else null
        if (state.value.busy) { showError("Дождитесь окончания подготовки"); return@withLock }
        if (state.value.enrollment?.recording == true) { showError("Сначала остановите текущую запись"); return@withLock }
        update { it.copy(busy = true, error = null) }
        try {
            if (state.value.listening && !glassesActive) {
                pauseLocked(null); resumeAfterEnrollment = true
            }
            enrollment?.close()
            val recorder = EnrollmentRecorder(models, pipeline::singleEnrollmentSpeaker, state.value.preferences.voiceModel(glassesActive)).also { enrollment = it }
            recorder.onUpdate = progressUpdate@{ progress ->
                if (enrollment !== recorder) return@progressUpdate
                val wasRecording = state.value.enrollment?.recording == true
                update { it.copy(enrollment = progress) }
                if (wasRecording && !progress.recording) scope.launch {
                    operations.withLock {
                        if (enrollment === recorder && !progress.recording && probeTarget == null) {
                            stopSampleLocked()
                            if (progress.canSave) try { recorder.save { vectors ->
                                if (owner == null) {
                                    repository.saveProfiles(vectors, consent = true)
                                    refreshContacts()
                                } else {
                                    val profile = vectors.single()
                                    val db = checkNotNull(recorder.calibrationRmsDb)
                                    if (contacts.none { it.id == owner.id }) check(repository.upsert(owner) == owner.id)
                                    repository.saveCalibration(profile, consent = true)
                                    refreshContacts()
                                    check(profiles.any { it.id == profile.id })
                                    settings.update { it.copy(wearerContactId = owner.id, wearerRmsDb = db, wearerProfileId = profile.id) }
                                }
                            } }
                            catch (failure: Exception) {
                                logFailure("VM.saveEnrollment", failure)
                                update { it.copy(enrollment = progress.copy(canSave = false, busy = false,
                                    qualityMessage = "Не удалось сохранить голос. Попробуйте ещё раз.")) }
                            }
                        }
                    }
                }
            }
            recorder.onError = ::showError
            recorder.onQuality = { reports.log(it) }
            val external = glassesActive
            if (external) startSampleLocked(if (owner != null) ReportPart.CALIBRATION else ReportPart.CONTACT, recorder::accept)
            recorder.start(id ?: checkNotNull(owner).id, calibrating = owner != null)
            if (!external) startSampleLocked(ReportPart.CONTACT, recorder::accept)
        } catch (failure: Exception) { logFailure("VM.startEnrollment", failure);
            stopSampleLocked()
            val failed = enrollment
            enrollment = null
            runCatching { failed?.stop() }.onFailure { logFailure("VM.stopFailedEnrollment", it) }; failed?.close()
            update { it.copy(enrollment = null, signalLevel = 0f) }
            showError("Не удалось начать запись образца. Проверьте микрофон и модели.")
            resumeConversationIfNeeded()
        }
        update { it.copy(busy = false) }
    } } }
    private fun stopEnrollment() {
        if (probeTarget != null) { finishProbe(); return }
        val recorder = enrollment ?: return
        scope.launch { operations.withLock {
            if (enrollment !== recorder) return@withLock
            stopSampleLocked()
            recorder.stop()
        } }
    }

    private fun cancelEnrollment() { scope.launch { operations.withLock { if (state.value.enrollment != null) discardEnrollmentLocked() } } }
    private suspend fun discardEnrollmentLocked() {
        probeTimer?.cancel(); probeTimer = null; probeTarget = null
        stopSampleLocked()
        probeRing.clear(); probeEvaluator?.close(); probeEvaluator = null
        val old = enrollment; enrollment = null
        runCatching { old?.stop() }.onFailure { logFailure("VM.discardEnrollment", it) }; old?.close()
        update { it.copy(enrollment = null, signalLevel = 0f) }
        resumeConversationIfNeeded()
    }
    private fun resumeConversationIfNeeded() {
        if (resumeAfterEnrollment) { resumeAfterEnrollment = false; if (screenVisible && state.value.paused) start() }
    }
    private fun testVoice(id: String) { scope.launch { operations.withLock {
        if (!sampleReady()) return@withLock
        if ((!glassesActive && (state.value.listening || state.value.paused)) || state.value.busy || state.value.enrollment?.recording == true) {
            showError("Сначала остановите запись или разговор"); return@withLock
        }
        val model = state.value.preferences.voiceModel(glassesActive)
        if (profiles.none { it.contactId == id && it.modelId == model.id && it.modelVersion == model.version }) {
            showError("Нет образца для ${model.label}. Нажмите «Записать голос»."); return@withLock
        }
        enrollment?.close(); enrollment = null
        probeTarget = id; probeRing.clear()
        update { it.copy(error = null, enrollment = UiEnrollment(id, recording = true, isProbe = true,
            qualityMessage = "Говорите обычным голосом шесть секунд. Эта проверка не изменяет голосовой профиль.")) }
        try {
            startSampleLocked(ReportPart.CONTACT) { chunk ->
                probeRing.append(chunk)
                update { old -> old.copy(enrollment = old.enrollment?.copy(elapsedSeconds = (probeRing.durationMs / 1000).toInt(), signalLevel = enrollmentLevel(chunk.pcm))) }
            }
            probeTimer = scope.launch { delay(6000); finishProbe() }
        } catch (failure: Exception) { logFailure("VM.testVoice", failure);
            stopSampleLocked()
            probeTarget = null; probeRing.clear()
            update { it.copy(enrollment = null, error = "Не удалось записать проверочную фразу") }
        }
    } } }
    private fun finishProbe() { scope.launch { operations.withLock {
        val id = probeTarget ?: return@withLock
        probeTarget = null; probeTimer?.cancel(); probeTimer = null
        stopSampleLocked()
        val audio = probeRing.snapshot()
        probeRing.clear()
        update { it.copy(enrollment = it.enrollment?.copy(recording = false, busy = true, signalLevel = 0f,
            qualityMessage = "Сравниваем новую фразу с защищёнными профилями…")) }
        try {
            val target = contacts.firstOrNull { it.id == id } ?: throw IllegalStateException("Контакт удалён")
            check(audio != null)
            val probe = VoiceProbe(models, state.value.preferences.voiceModel(glassesActive)).also { probeEvaluator = it }
            val result = probe.evaluate(audio, target, contacts, profiles)
            update { it.copy(enrollment = it.enrollment?.copy(busy = false, qualityMessage = result)) }
        } catch (failure: Exception) { logFailure("VM.finishProbe", failure);
            update { it.copy(enrollment = it.enrollment?.copy(busy = false, qualityMessage = "Не удалось проверить голос. Повторите запись в тихом месте.")) }
        } finally { audio?.pcm?.fill(0f); probeEvaluator?.close(); probeEvaluator = null }
    } } }
    private fun rememberSpeaker(speaker: String, contact: String) { scope.launch { operations.withLock {
        if (isOwnVoice(speaker)) return@withLock
        runCatching {
            val voices = pipeline.rememberSpeaker(speaker, contact)
            repository.saveProfiles(voices, consent = true)
            update { it.copy(status = "Голос запомнен") }
        }.onFailure { logFailure("VM.rememberSpeaker", it); showError("Недостаточно чистой речи одного человека. Остановите разговор и запишите образец в карточке контакта.") }
    } } }
    private fun pause(message: String?) {
        if (glassesActive) {
            val active = session ?: return
            // Invalidate a queued Start before waiting for its operation lock.
            active.device.cancelPendingResume()
            active.blockBackup()
            scope.launch { operations.withLock {
                if (session === active && state.value.listening) {
                    active.pause(true)
                    if (message != null) showError(message)
                }
            } }
            return
        }
        capture.requestStop()
        scope.launch { operations.withLock { if (state.value.listening) pauseLocked(message) } }
    }
    private suspend fun pauseLocked(message: String?) {
        releasePhoneService()
        if (playback != null) {
            manuallyPaused = true
            finishPlayback()
        }
        pauseAtMs = android.os.SystemClock.elapsedRealtime()
        withContext(Dispatchers.IO) { capture.stop() }
        update { it.copy(listening = false, paused = true, signalLevel = 0f,
            status = if (it.devicePlayback) "Звук устройства на паузе" else "Разговор на паузе · микрофон освобождён", error = message ?: it.error) }
    }
    fun onForeground(owner: Any) {
        foreground.resume(owner)
        reports.foreground = true; reports.log("foreground")
        scope.launch {
            val ready = state.first { it.preferencesLoaded && !it.busy }
            if (screenVisible && ready.preferences.g2Enabled && !glassesActive &&
                app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) setG2(true)
        }
    }
    fun onBackground(owner: Any) {
        if (!foreground.stop(owner)) return
        refreshReportState()
        reports.foreground = false; reports.log("background reportActive=${reports.backgroundActive}", true)
        if (glassesActive) {
            if (state.value.enrollment?.recording == true) cancelEnrollment()
            return
        }
        if (playback != null) return
        if (phoneReady && state.value.listening && PhoneCaptionService.notificationsEnabled(app)) return
        releasePhoneService()
        // AudioRecord must stop now, even when operations is occupied compiling a GPU graph.
        // Serialized cleanup below can finish later; it cannot start another capture in the background.
        capture.requestStop()
        if (state.value.enrollment?.recording == true) stopEnrollment()
        if (state.value.listening) { manuallyPaused = true; pause(null) }
    }
    fun close() {
        if (failureReports === reports) failureReports = null
        reports.close()
        releasePhoneService()
        scope.cancel()
        power.removeThermalStatusListener(thermalListener)
        capture.requestStop()
        summaryBuffer.clear(); conversationStartedAt = null
        probeTimer?.cancel(); probeTarget = null; probeRing.clear(); probeEvaluator?.close(); probeEvaluator = null
        val oldEnrollment = enrollment; enrollment = null
        // Complete native cleanup on the owning workers, even when another engine reports an error.
        CoroutineScope(Dispatchers.Default).launch {
            try { capture.close() }
            finally { try { pipeline.stop() }
                finally { pipeline.close(); oldEnrollment?.close(); repository.close(); summaryRepository.close() } }
        }
    }
}
