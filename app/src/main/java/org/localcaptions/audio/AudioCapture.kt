package org.localcaptions.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.os.Handler
import android.os.Looper
import org.localcaptions.BuildConfig
import org.localcaptions.core.AudioChunk
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.localcaptions.core.enrollmentLevel

data class AudioInput(val id: Int?, val name: String, val detail: String, val bluetooth: Boolean = false)

/** Single microphone owner. Only an explicitly selected Bluetooth input changes communication routing. */
class AudioCapture(private val context: Context) : Closeable {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)
    private var preferredId: Int? = null
    private var communicationDeviceId: Int? = null
    private var previousMode: Int? = null
    private var resumeCapture: ((Int?) -> Unit)? = null
    @Volatile private var nextSample = 0L
    var onBluetoothFallback: () -> Unit = {}
    var onDevices: () -> Unit = {}
    internal val microphone = kotlinx.coroutines.flow.MutableStateFlow(microphoneLabel(null, null))
    var onRoute: (String) -> Unit = {}
    var onLevel: (Float) -> Unit = {}
    var onError: (String) -> Unit = {}
    var onInterrupted: (String) -> Unit = {}
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { onDevices() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onDevices()
            synchronized(this@AudioCapture) {
                if (removedDevices.any { it.id == preferredId || it.id == communicationDeviceId } && running.get()) {
                    val fallback = inputsRaw().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    if (communicationDeviceId != null) {
                        if (fallback == null) {
                            requestStop()
                            onInterrupted("Bluetooth-микрофон отключён; микрофон телефона недоступен.")
                        } else {
                            try {
                                selectInput(fallback.id)
                                onBluetoothFallback()
                                onError("Bluetooth-микрофон отключён. Используется микрофон телефона; проверьте фактический вход.")
                            } catch (_: Exception) {
                                onInterrupted("Bluetooth-микрофон отключён. Не удалось открыть микрофон телефона.")
                            }
                        }
                        return
                    }
                    if (fallback == null) {
                        onInterrupted("Выбранный микрофон отключён; встроенный вход недоступен. Выберите доступный микрофон.")
                    } else {
                        val accepted = runCatching { recorder?.setPreferredDevice(fallback) == true }.getOrDefault(false)
                        preferredId = fallback.id
                        onError(if (accepted) "Выбранный микрофон отключён. Запрошен микрофон телефона; проверьте фактический вход."
                            else "Выбранный микрофон отключён. Android не подтвердил резервный вход; проверьте фактический микрофон.")
                    }
                }
            }
        }
    }
    private val routeListener = AudioRouting.OnRoutingChangedListener { routing ->
        if (routing !== recorder || !running.get()) return@OnRoutingChangedListener
        val actual = runCatching { routing.routedDevice }.getOrNull()
        microphone.value = microphoneLabel(actual?.type, actual?.let(::input))
        val requested = preferredId
        onRoute(if (actual == null) "Фактический вход пока неизвестен" else {
            val name = label(actual)
            if (differentInput(requested, actual)) "$name · система выбрала другой вход" else name
        })
    }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val r = recorder ?: return
            val config = configs.firstOrNull { it.clientAudioSessionId == r.audioSessionId }
            if (config?.isClientSilenced == true) onInterrupted("Микрофон приостановлен Android: звонок или другое приложение. После освобождения нажмите «Продолжить разговор».")
        }
    }
    init { manager.registerAudioDeviceCallback(deviceCallback, handler) }
    private fun inputsRaw() = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
    // Keep every physical port ID for saved preferences; only the picker groups phone ports.
    fun inputs(): List<AudioInput> = listOf(AudioInput(null, "Автоматически", "Android выберет микрофон сам")) +
        inputsRaw().mapNotNull { input(it) }.distinctBy { it.id }
    fun builtInId(): Int? = inputsRaw().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.id
    @Synchronized fun selectInput(id: Int?) {
        val device = if (id == null) null else inputsRaw().firstOrNull { it.id == id }
        if (id != null && device == null) { onError("Этот аудиовход недоступен"); return }
        if (running.get() && (communicationDeviceId != null || isBluetooth(device))) {
            if (id == preferredId) return
            val resume = checkNotNull(resumeCapture)
            stop()
            resume(id)
            return
        }
        preferredId = id
        recorder?.let { if (!it.setPreferredDevice(device)) onError("Android не принял выбор микрофона. Проверьте фактический вход.") }
    }
    private fun isBluetooth(device: AudioDeviceInfo?) = device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        device?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    private fun routeBluetooth(input: AudioDeviceInfo) {
        check(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            "Разрешите подключение Bluetooth"
        }
        val candidates = manager.availableCommunicationDevices.filter { it.type == input.type }
        val output = candidates.singleOrNull { input.address.isNotBlank() && it.address == input.address }
            ?: candidates.singleOrNull { it.productName == input.productName }
            ?: error("Bluetooth-гарнитура недоступна для режима звонка")
        previousMode = manager.mode
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        check(manager.setCommunicationDevice(output)) { "Android не принял Bluetooth-гарнитуру" }
        communicationDeviceId = output.id
    }
    private fun releaseCommunication() {
        if (previousMode == null) return
        runCatching { manager.clearCommunicationDevice() }
        runCatching { if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = previousMode!! }
        previousMode = null
        communicationDeviceId = null
    }
    fun start(sessionId: String, requestedInput: Int?, onChunk: (AudioChunk) -> Unit) = startAt(sessionId, requestedInput, 0, onChunk)
    fun startBuiltIn(onChunk: (AudioChunk) -> Unit) {
        startAt("g2-backup", checkNotNull(builtInId()), 0, onChunk, requireBuiltIn = true)
    }
    @Synchronized fun startAt(sessionId: String, requestedInput: Int?, startSample: Long, onChunk: (AudioChunk) -> Unit,
        requireBuiltIn: Boolean = false) {
        check(!running.get()) { "Микрофон уже занят" }
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { "Разрешите доступ к микрофону" }
        preferredId = requestedInput
        // 16 kHz is accepted by CAM++/Nemotron; Sherpa resamples to T-one's 8 kHz.
        val sampleRate = 16000
        val minBytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBytes > 0) { "Устройство не поддерживает запись 16 кГц" }
        val device = requestedInput?.let { id -> inputsRaw().firstOrNull { it.id == id } }
        if (requestedInput != null && device == null) error("Выбранный микрофон недоступен")
        val bluetooth = isBluetooth(device)
        if (bluetooth) {
            try { routeBluetooth(checkNotNull(device)) }
            catch (e: Exception) { releaseCommunication(); throw e }
        }
        val r = try { AudioRecord.Builder().setAudioSource(if (bluetooth) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBytes * 4, sampleRate * 2)).build() }
        catch (e: Exception) { releaseCommunication(); throw e }
        try {
            check(r.state == AudioRecord.STATE_INITIALIZED) { "Не удалось открыть микрофон" }
            if (!r.setPreferredDevice(device)) {
                check(!requireBuiltIn) { "Built-in microphone unavailable" }
                onError("Предпочтительный вход не принят Android")
            }
            r.addOnRoutingChangedListener(routeListener, handler)
            r.registerAudioRecordingCallback(context.mainExecutor, recordingCallback)
            r.startRecording()
            check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Микрофон занят другим приложением" }
            recorder = r
            nextSample = startSample
            resumeCapture = { id -> startAt(sessionId, id, nextSample, onChunk) }
            running.set(true)
            handler.post { routeListener.onRoutingChanged(r) }
            thread = Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                val data = ShortArray(1600)
                var sample = startSample
                var previousLevelTime = 0L
                try {
                    while (running.get()) {
                        val count = r.read(data, 0, data.size, AudioRecord.READ_BLOCKING)
                        if (!running.get()) break
                        check(count > 0) { "Захват микрофона прерван ($count)" }
                        if (requireBuiltIn) check(r.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                            "Android did not route the built-in microphone"
                        }
                        val pcm = FloatArray(count) { data[it] / 32768f }
                        val chunk = AudioChunk(sessionId, sample, sampleRate, pcm)
                        sample += count
                        nextSample = sample
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - previousLevelTime >= 200) {
                            onLevel(enrollmentLevel(pcm))
                            previousLevelTime = now
                        }
                        onChunk(chunk) // Transfers ownership: the consumer may immediately erase PCM.
                    }
                } catch (_: SecurityException) {
                    if (running.compareAndSet(true, false)) onInterrupted("Доступ к микрофону отозван. Разрешите запись и продолжите разговор.")
                } catch (_: Exception) {
                    if (running.compareAndSet(true, false)) onInterrupted("Запись прервана. Проверьте микрофон и продолжите разговор.")
                }
                finally { data.fill(0); running.set(false) }
            }, "captions-audio").also { it.start() }
        } catch (e: Exception) { r.release(); releaseCommunication(); throw e }
    }
    @Synchronized fun startDebugWav(sessionId: String, path: String, startSample: Long, onChunk: (AudioChunk) -> Unit) {
        check(BuildConfig.DEBUG)
        check(!running.get())
        val file = File(path).canonicalFile
        require(file.toPath().startsWith(context.filesDir.canonicalFile.toPath()))
        val samples = DiagnosticAudio.readMono16kPcmWav(file)
        preferredId = null
        onRoute("Отладка: файл ${file.name}")
        running.set(true)
        thread = Thread({
            var offset = 0
            var sample = startSample
            var deadline = android.os.SystemClock.elapsedRealtime()
            try {
                while (running.get()) {
                    deadline += 100
                    android.os.SystemClock.sleep((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    if (!running.get()) break
                    val count = minOf(1600, samples.size - offset)
                    val pcm = FloatArray(1600)
                    samples.copyInto(pcm, 0, offset, offset + count)
                    offset += count
                    if ((sample + pcm.size - startSample) % 3200 == 0L) onLevel(enrollmentLevel(pcm))
                    onChunk(AudioChunk(sessionId, sample, 16000, pcm))
                    sample += pcm.size
                }
            } catch (_: Exception) {
                if (running.compareAndSet(true, false)) onInterrupted("Отладочное воспроизведение прервано")
            } finally { running.set(false) }
        }, "captions-audio").also { it.start() }
    }
    /** Stops recording immediately, without waiting for a model worker or joining the reader. */
    @Synchronized fun requestStop() {
        running.set(false)
        runCatching { recorder?.stop() }
        releaseCommunication()
    }
    @Synchronized fun stop() {
        running.set(false)
        val r = recorder
        runCatching { r?.stop() }
        thread?.join(1500)
        thread = null
        if (r != null) {
            runCatching { r.removeOnRoutingChangedListener(routeListener) }
            runCatching { r.unregisterAudioRecordingCallback(recordingCallback) }
            r.release()
        }
        recorder = null
        microphone.value = microphoneLabel(null, null)
        resumeCapture = null
        releaseCommunication()
        onLevel(0f)
    }
    override fun close() { stop(); manager.unregisterAudioDeviceCallback(deviceCallback) }
    private fun differentInput(requested: Int?, actual: AudioDeviceInfo) =
        requested != null && requested != actual.id && !(actual.type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
            inputsRaw().any { it.id == requested && it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC })

    private fun input(device: AudioDeviceInfo) = physicalInput(device.id, device.type, device.productName.toString(), android.os.Build.MODEL)
    private fun label(device: AudioDeviceInfo) = input(device)?.name ?: "Другой вход Android"
}

internal fun microphoneLabel(type: Int?, input: AudioInput?): String = when (type) {
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Микрофон проводных наушников"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Микрофон Bluetooth-наушников"
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-микрофон"
    else -> input?.name ?: "Определяем микрофон…"
}

internal const val PHONE_MIC = "Микрофон телефона"

internal fun physicalInput(id: Int, type: Int, product: String, phoneModel: String): AudioInput? {
    val bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
    val kind = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> return AudioInput(id, PHONE_MIC, "")
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth-микрофон"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-микрофон"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Микрофон проводной гарнитуры"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Линейный вход"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Цифровой вход"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "Вход HDMI"
        AudioDeviceInfo.TYPE_DOCK -> "Микрофон док-станции"
        else -> return null
    }
    val model = product.trim().takeUnless { it.isBlank() || it.equals(phoneModel, ignoreCase = true) }
    return AudioInput(id, if (model == null) kind else "$kind: $model", "", bluetooth)
}
