package org.localcaptions.audio

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt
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
import org.localcaptions.core.acceptsEnrollmentPhrase
import org.localcaptions.core.enrollmentConsensus
import org.localcaptions.core.enrollmentPhrases
import org.localcaptions.core.EnrollmentQualityEvaluator
import org.localcaptions.ml.NemotronFullDiarizer
import org.localcaptions.core.PcmRingBuffer
import org.localcaptions.core.SpeechSpan
import org.localcaptions.core.VoiceProfile
import org.localcaptions.data.ContactRepository
import org.localcaptions.ml.ModelRepository
import org.localcaptions.ml.SherpaEmbedding
import org.localcaptions.ml.SileroSpeechGate
import org.localcaptions.ui.UiEnrollment

/**
 * One consenting speaker, no other conversation. The host owns the only AudioCapture and feeds
 * this helper; it never opens a microphone or writes PCM to disk. Callbacks run on its worker.
 * Silero locates speech; Nemotron checks candidate phrases for simultaneous speakers.
 */
class EnrollmentRecorder(private val models: ModelRepository) : AutoCloseable {
    var onUpdate: (UiEnrollment) -> Unit = {}
    var onError: (String) -> Unit = {}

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
    private val evaluator = EnrollmentQualityEvaluator()
    private var gate: SileroSpeechGate? = null
    private var state: UiEnrollment? = null
    private val epoch = AtomicInteger()
    private var diarizer: NemotronFullDiarizer? = null
    private var engine: SherpaEmbedding? = null
    private val profiles = mutableListOf<VoiceProfile>()
    private var result: VoiceProfile? = null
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
                clearModels(); ring.clear(); profiles.clear(); result = null
                commands.cancel()
                dispatcher.close()
            }
        }.invokeOnCompletion {
            // Also covers closing immediately after construction, before the coroutine starts.
            commands.cancel()
            dispatcher.close()
        }
    }

    /** The host must obtain explicit consent before invoking start. A binding alone is insufficient. */
    suspend fun start(contactId: String) = onWorker {
        require(contactId.isNotBlank())
        accepting.set(false)
        recording = false
        clearModels(); resetPhrase(); profiles.clear(); result = null
        state = UiEnrollment(contactId, busy = true, qualityMessage = "Подготовка записи…")
        publish()
        try {
            gate = SileroSpeechGate(File(models.directory("silero"), "silero_vad.onnx"))
            diarizer = NemotronFullDiarizer(models.directory("nemotron"), models.hexagon)
            engine = SherpaEmbedding(File(models.directory("campplus"), "campplus.onnx"))
            recording = true
            state = UiEnrollment(contactId, recording = true, qualityMessage = "Прочитайте вслух. Остальные пусть помолчат.")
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
            resetPhrase(); state = state?.copy(retry = false, qualityMessage = "Прочитайте эту фразу ещё раз.")
            publish(); accepting.set(true)
        }
    }

    suspend fun save(repository: ContactRepository): Int = onWorker {
        val profile = checkNotNull(result); result = null
        repository.saveProfile(profile, consent = true)
        state = state?.copy(canSave = false, qualityMessage = "Голос запомнен", saved = true, busy = false)
        publish(); 1
    }

    private fun clearModels() {
        gate?.close(); gate = null; engine?.close(); engine = null; diarizer?.close(); diarizer = null
    }
    private fun resetPhrase() {
        epoch.incrementAndGet(); ring.clear(); previousEnd = null; sourceSession = null
        lastAnalysisMs = 0; overflow.set(false)
    }
    private fun retry(message: String) {
        accepting.set(false); resetPhrase()
        state = state?.copy(retry = true, signalLevel = 0f, qualityMessage = message); publish()
    }
    private fun process(chunk: AudioChunk) {
        if (overflow.getAndSet(false) || (previousEnd != null && previousEnd != chunk.startSample) ||
            (sourceSession != null && sourceSession != chunk.sessionId)) {
            retry("Микрофон пропустил часть фразы."); return
        }
        previousEnd = chunk.startSample + chunk.pcm.size; sourceSession = chunk.sessionId
        ring.append(chunk)
        val level = (sqrt(chunk.pcm.sumOf { it.toDouble() * it } / chunk.pcm.size) * 8).toFloat().coerceIn(0f, 1f)
        state = state?.let { it.copy(signalLevel = .7f * it.signalLevel + .3f * level) }; publish()
        val duration = ring.durationMs
        if (duration < 2250 || duration - lastAnalysisMs < 500) return
        lastAnalysisMs = duration
        val audio = ring.snapshot() ?: return
        try {
            val spans = gate!!.speechSpans(audio.pcm, audio.startMs)
            val quality = evaluator.evaluate(audio, spans)
            if (quality.clippingFraction > 0) { retry("Слишком громко. Отодвиньте телефон немного дальше."); return }
            if (!acceptsEnrollmentPhrase(quality) || (audio.endMs - spans.last().endMs < 250 && quality.cleanSpeechMs < 4000)) {
                if (duration >= 11000) retry("Мало чёткой речи. Поднесите телефон ближе и прочитайте фразу целиком.")
                return
            }
            accepting.set(false)
            val detector = checkNotNull(diarizer)
            detector.start(audio.sessionId, audio.startMs)
            val activity = detector.acceptAudio(audio) + detector.flush()
            if (activity.none { !it.overlap } || activity.any { it.overlap }) {
                retry("Не удалось выделить один голос. Пусть говорит только один человек."); return
            }
            val speech = speechOnly(audio, spans)
            val extractor = checkNotNull(engine)
            try {
                val vector = extractor.extract(speech)
                try { profiles += VoiceProfile(contactId = state!!.contactId, modelId = extractor.modelId,
                    modelVersion = extractor.modelVersion, embedding = vector, quality = quality.quality) }
                finally { vector.fill(0f) }
            } finally { speech.fill(0f) }
            resetPhrase()
            if (profiles.size == enrollmentPhrases.size) {
                result = enrollmentConsensus(profiles)
                end(if (result != null) "Сохраняем голос…" else "Мало похожих фраз одного голоса. Попробуйте в более тихом месте.")
            } else {
                state = state?.copy(phraseIndex = profiles.size, qualityMessage = "Прочитайте следующую фразу.", signalLevel = 0f)
                publish(); accepting.set(true)
            }
        } finally { audio.pcm.fill(0f) }
    }
    private fun end(message: String) {
        accepting.set(false); recording = false; resetPhrase(); profiles.clear(); clearModels()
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
