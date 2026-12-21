package org.localcaptions.audio

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.localcaptions.ml.GigaAMV4Asr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.localcaptions.logFailure
import org.localcaptions.core.AudioChunk
import org.localcaptions.core.VoiceModel
import org.localcaptions.core.acceptsEnrollmentPhrase
import org.localcaptions.core.consistentTakes
import org.localcaptions.core.EnrollmentAugment
import org.localcaptions.core.consistentTakesMinimum
import org.localcaptions.core.enrollmentViews
import org.localcaptions.core.enrollmentLevel
import org.localcaptions.core.normalizeTake
import org.localcaptions.core.matchedWords
import org.localcaptions.core.phraseRead
import org.localcaptions.core.EnrollmentIssue
import org.localcaptions.core.enrollmentPhrases
import org.localcaptions.core.EnrollmentQualityEvaluator
import org.localcaptions.core.PcmRingBuffer
import org.localcaptions.core.SpeechSpan
import org.localcaptions.core.VoiceProfile
import org.localcaptions.ml.ModelRepository
import org.localcaptions.ml.SpeakerEmbedding
import org.localcaptions.ml.SileroSpeechGate
import org.localcaptions.ui.UiEnrollment
import org.localcaptions.ui.readingPrompt

/**
 * One consenting speaker, no other conversation. The host owns the only AudioCapture and feeds
 * this helper; it never opens a microphone or writes PCM to disk. Callbacks run on its worker.
 * Silero locates speech; Nemotron checks candidate phrases for simultaneous speakers.
 */
class EnrollmentRecorder(private val models: ModelRepository,
    private val singleSpeaker: suspend (AudioChunk) -> Boolean? = { null },
    private val voiceModel: VoiceModel = VoiceModel.CAM,
) : AutoCloseable {
    var onUpdate: (UiEnrollment) -> Unit = {}
    var onError: (String) -> Unit = {}
    var onQuality: (String) -> Unit = {}

    private sealed interface Command {
        class Pcm(val chunk: AudioChunk, val step: Int) : Command
        class Work(val run: suspend () -> Unit, val cancel: () -> Unit) : Command
    }
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "captions-enrollment")
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val accepting = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val overflow = AtomicBoolean(false)
    private val commands = Channel<Command>(32, onUndeliveredElement = { command ->
        when (command) {
            is Command.Pcm -> command.chunk.pcm.fill(0f)
            is Command.Work -> command.cancel()
        }
    })
    private val ring = PcmRingBuffer(16000, 12)
    private val evaluator = EnrollmentQualityEvaluator(minimumRms = .0018f)
    private var gate: SileroSpeechGate? = null
    private var state: UiEnrollment? = null
    private val epoch = AtomicInteger()
    private var engine: SpeakerEmbedding? = null
    private val profiles = mutableListOf<VoiceProfile>()
    private val takes = mutableListOf<FloatArray>()
    private var asr: GigaAMV4Asr? = null
    private val heard = linkedMapOf<String, String>()
    private var accepted = emptyList<Int>()
    private var result: List<VoiceProfile>? = null
    var calibrationRmsDb: Float? = null
        private set
    private var recording = false
    private var lastAnalysisMs = 0L
    private var previousEnd: Long? = null
    private var sourceSession: String? = null

    init {
        scope.launch {
            try {
                for (command in commands) when (command) {
                    is Command.Work -> command.run()
                    is Command.Pcm -> try {
                        if (recording && accepting.get() && command.step == epoch.get()) process(command.chunk)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { logFailure("Enrollment.process", failure); abort("Не удалось проверить запись голоса. Повторите запись в тихом месте.") }
                    finally { command.chunk.pcm.fill(0f) }
                }
            } finally {
                accepting.set(false)
                clearModels(); ring.clear(); clearTakes(); heard.clear(); result = null
                commands.cancel()
                dispatcher.close()
            }
        }.invokeOnCompletion {
            // Also covers closing immediately after construction, before the coroutine starts.
            commands.cancel()
            dispatcher.close()
        }
    }

    /** Only an explicit recording action starts enrollment, never saving a name alone. */
    suspend fun start(contactId: String, calibrating: Boolean = false) = onWorker {
        require(contactId.isNotBlank())
        accepting.set(false)
        recording = false
        clearModels(); resetPhrase(); clearTakes(); result = null
        calibrationRmsDb = null
        state = UiEnrollment(contactId, busy = true, isProbe = calibrating, calibrating = calibrating,
            qualityMessage = "Подготовка записи…")
        publish()
        try {
            gate = SileroSpeechGate(File(models.directory("silero"), "silero_vad.onnx"))
            engine = models.openSpeaker(voiceModel)
            asr = GigaAMV4Asr(models.directory("gigaam-v4"))
            recording = true
            state = state!!.copy(recording = true, busy = false, qualityMessage = if (calibrating)
                "Для калибровки определим громкость и запомним голос." else "Прочитайте вслух. Остальные пусть помолчат.")
            accepting.set(true)
            publish()
        } catch (error: Exception) {
            abort(error.message ?: "Не удалось подготовить запись голоса.")
            throw error
        }
    }

    /** Nonblocking audio-thread entry. A defensive copy prevents sharing mutable PCM with ASR. */
    fun accept(chunk: AudioChunk) {
        val step = epoch.get()
        if (!accepting.get() || closed.get()) return
        if (chunk.sampleRate != 16000 || chunk.pcm.size > 16000) {
            overflow.set(true)
            return
        }
        val owned = AudioChunk(chunk.sessionId, chunk.startSample, chunk.sampleRate, chunk.pcm.copyOf())
        if (!commands.trySend(Command.Pcm(owned, step)).isSuccess) {
            owned.pcm.fill(0f)
            overflow.set(true)
        }
    }

    /** Interrupt rather than saving an incomplete take. The host stops AudioCapture too. */
    suspend fun stop() {
        accepting.set(false)
        onWorker {
            if (recording) end("Запись прервана. Попробуйте ещё раз.")
        }
    }

    suspend fun retryPhrase() = onWorker {
        if (recording && state?.retry == true) {
            resetPhrase(); state = state?.copy(retry = false, elapsedSeconds = 0, qualityMessage = "Прочитайте текст ещё раз.")
            publish(); accepting.set(true)
        }
    }

    suspend fun finishEarly() = onWorker {
        if (recording && (state?.usableSeconds ?: 0) >= 20) try { finish() }
        catch (failure: Exception) { abort("Не удалось обработать запись голоса.") }
    }

    suspend fun save(persist: suspend (List<VoiceProfile>) -> Unit): Int = onWorker {
        val profile = checkNotNull(result); result = null
        persist(profile)
        state = state?.copy(canSave = false, qualityMessage = if (calibrationRmsDb != null)
            "Голос владельца откалиброван по микрофону очков." else "Голос запомнен", saved = true, busy = false)
        publish(); profile.size
    }

    private fun clearTakes() { takes.forEach { it.fill(0f) }; takes.clear(); profiles.clear(); accepted = emptyList() }
    private fun clearModels() {
        asr?.close(); asr = null
        gate?.close(); gate = null; engine?.close(); engine = null
    }
    private fun resetPhrase() {
        epoch.incrementAndGet(); heard.clear(); ring.clear(); state = state?.copy(matched = emptySet()); previousEnd = null; sourceSession = null
        lastAnalysisMs = 0; overflow.set(false)
    }
    private fun retry(message: String) {
        accepting.set(false); resetPhrase()
        state = state?.copy(retry = true, signalLevel = 0f, qualityMessage = message); publish()
    }
    private suspend fun process(chunk: AudioChunk) {
        if (overflow.getAndSet(false) || (previousEnd != null && previousEnd != chunk.startSample) ||
            (sourceSession != null && sourceSession != chunk.sessionId)) {
            retry("Микрофон пропустил часть фразы."); return
        }
        if (previousEnd == null) asr!!.start(chunk.sessionId)
        previousEnd = chunk.startSample + chunk.pcm.size; sourceSession = chunk.sessionId
        ring.append(chunk)
        val prompt = state!!.readingPrompt
        val results = asr!!.acceptAudio(chunk)
        results.forEach { heard[it.segmentId] = it.text }
        val matched = if (results.isEmpty()) state!!.matched else matchedWords(prompt, heard.values.joinToString(" "))
        val level = enrollmentLevel(chunk.pcm)
        val duration = ring.durationMs
        state = state?.let { it.copy(signalLevel = .55f * it.signalLevel + .45f * level, matched = matched,
            elapsedSeconds = (duration / 1000).toInt()) }; publish()
        val calibrating = state!!.calibrating
        if (calibrating && duration < 6000) return
        if (duration < 2250 || duration - lastAnalysisMs < 500) return
        lastAnalysisMs = duration
        val audio = ring.snapshot() ?: return
        try {
            val spans = gate!!.speechSpans(audio.pcm, audio.startMs)
            val quality = (if (calibrating) EnrollmentQualityEvaluator() else evaluator).evaluate(audio, spans)
            onQuality("sample calibration=$calibrating phrase=${state!!.phraseIndex} matched=${matched.size} " +
                "ms=$duration speechMs=${quality.cleanSpeechMs} rms=${quality.rms} issues=${quality.issues}")
            if (EnrollmentIssue.CLIPPING in quality.issues) { retry("Слишком громко. Говорите чуть тише."); return }
            if (calibrating) {
                if (!quality.usableForProfile || quality.cleanSpeechMs < 3000) {
                    retry("Мало чёткой речи. Прочитайте обе фразы обычным голосом."); return
                }
            } else if (!phraseRead(prompt, matched) || !acceptsEnrollmentPhrase(quality) || audio.endMs - spans.last().endMs < 250) {
                if (duration >= 11000) retry(if (!phraseRead(prompt, matched)) "Не расслышали всю фразу. Прочитайте слова на экране." else "Мало чёткой речи. Говорите ближе к микрофону.")
                return
            }
            accepting.set(false)
            if (singleSpeaker(audio) == false) {
                retry("Не удалось выделить один голос. Пусть говорит только один человек."); return
            }
            val extractor = checkNotNull(engine)
            if (calibrating) {
                // Preserve original microphone gain; contact enrollment normalizes its takes.
                calibrationRmsDb = 20f * kotlin.math.log10(quality.rms)
                val vector = extractor.extract(audio.pcm)
                try {
                    result = listOf(VoiceProfile(id = "g2:${java.util.UUID.randomUUID()}", contactId = state!!.contactId,
                        modelId = extractor.modelId, modelVersion = extractor.modelVersion,
                        embedding = vector, quality = quality.quality))
                } finally { vector.fill(0f) }
                end("Сохраняем калибровку голоса владельца…")
                return
            }
            val speech = speechOnly(audio, spans)
            normalizeTake(speech)
            try {
                val vector = extractor.extract(speech)
                try { profiles += VoiceProfile(contactId = state!!.contactId, modelId = extractor.modelId,
                    modelVersion = extractor.modelVersion, embedding = vector, quality = quality.quality) }
                finally { vector.fill(0f) }
                takes += speech
            } finally { if (takes.lastOrNull() !== speech) speech.fill(0f) }
            accepted = consistentTakes(profiles, minimum = consistentTakesMinimum(extractor.modelId))
            state = state?.copy(usableSeconds = (accepted.sumOf { profiles[it].quality.cleanSpeechMs } / 1000).toInt())
            resetPhrase()
            if (profiles.size == enrollmentPhrases.size) finish() else {
                state = state?.copy(phraseIndex = profiles.size, qualityMessage = "Прочитайте следующую фразу.", signalLevel = 0f)
                publish(); accepting.set(true)
            }
        } finally { audio.pcm.fill(0f) }
    }
    private fun finish() {
        accepting.set(false)
        if (state!!.usableSeconds < 20) { end("Не набралось 20 секунд похожей речи одного человека. Попробуйте ещё раз."); return }
        state = state?.copy(busy = true, qualityMessage = "Запись окончена. Запоминаем голос…"); publish()
        val extractor = checkNotNull(engine)
        val views = enrollmentViews(profiles, takes, accepted, extractor::extract).toMutableList()
        val longestIdx = accepted.maxByOrNull { takes[it].size }
        if (longestIdx != null && takes[longestIdx].size >= 24_000) {
            val aug = EnrollmentAugment.farFieldGlasses(takes[longestIdx])
            try {
                val vec = extractor.extract(aug)
                try {
                    views += VoiceProfile(
                        contactId = profiles[longestIdx].contactId,
                        modelId = extractor.modelId,
                        modelVersion = extractor.modelVersion,
                        embedding = vec,
                        quality = profiles[longestIdx].quality,
                    )
                } finally { vec.fill(0f) }
            } finally { aug.fill(0f) }
        }
        result = views
        end("Сохраняем голос…")
    }
    private fun end(message: String) {
        accepting.set(false); recording = false; resetPhrase(); clearTakes(); clearModels()
        state = state?.copy(recording = false, busy = result != null, canSave = result != null, retry = false,
            signalLevel = 0f, qualityMessage = message); publish()
    }
    private fun abort(message: String) { result = null; end(message); notifyError(message) }

    private fun speechOnly(audio: AudioChunk, intervals: List<SpeechSpan>): FloatArray {
        val mask = BooleanArray(audio.pcm.size)
        intervals.filterNot { it.overlap }.forEach { span ->
            val start = ((span.startMs * 16) - audio.startSample).coerceIn(0, mask.size.toLong()).toInt()
            val end = ((span.endMs * 16) - audio.startSample).coerceIn(0, mask.size.toLong()).toInt()
            if (end > start) mask.fill(true, start, end)
        }
        val compact = FloatArray(mask.count { it })
        var index = 0
        mask.indices.forEach { if (mask[it]) compact[index++] = audio.pcm[it] }
        return compact
    }

    private fun publish() { state?.let { value -> runCatching { onUpdate(value) }.onFailure { logFailure("Enrollment.update", it) } } }
    private fun notifyError(message: String) { runCatching { onError(message) }.onFailure { logFailure("Enrollment.error", it) } }

    private suspend fun <T> onWorker(block: suspend () -> T): T {
        check(!closed.get()) { "Регистрация голоса закрыта" }
        val result = CompletableDeferred<T>()
        commands.send(Command.Work(run = {
            try { result.complete(block()) }
            catch (error: Throwable) { result.completeExceptionally(error) }
        }, cancel = { result.completeExceptionally(CancellationException("Регистрация голоса закрыта")) }))
        return result.await()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            accepting.set(false)
            commands.cancel()
            scope.cancel()
        }
    }
}
