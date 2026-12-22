package org.localcaptions

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import org.localcaptions.core.AudioChunk

internal fun org.localcaptions.ui.AppUiState.canStartPlayback() =
    !g2Enabled && !preferences.g2Enabled && !busy && enrollment == null && !listening && (!paused || devicePlayback)

internal val playbackUsages = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN)

class PlaybackService : Service() {
    private var source: PlaybackSource? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            source?.interrupt() ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        if (source != null) return START_NOT_STICKY
        val runtime = captions.acquire { CaptionRuntime(application) }
        try {
            val channel = "playback"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Звук устройства", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, 0, Intent(this, PlaybackService::class.java).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, channel).setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Пара слов").setContentText("Звук устройства").setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val grant = checkNotNull(intent?.getParcelableExtra("grant", Intent::class.java))
            val projection = checkNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, grant))
            val input = PlaybackSource(projection, runtime) {
                source = null
                stopSelf()
                runtime.releaseServiceLease()
            }
            source = input
            runtime.startPlayback(input)
        } catch (_: Exception) {
            runtime.showError("Не удалось получить доступ к звуку устройства. Повторите запрос.")
            stopSelf(startId)
            captions.release()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        source?.interrupt()
        super.onDestroy()
    }
}

internal class PlaybackSource(
    private val projection: MediaProjection,
    private val runtime: CaptionRuntime,
    private val release: () -> Unit,
) {
    private var reader: Job? = null
    private var interrupted = false
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = interrupt()
    }
    init {
        try { projection.registerCallback(callback, Handler(Looper.getMainLooper())) }
        catch (failure: Exception) { projection.stop(); throw failure }
    }

    fun interrupt() {
        if (interrupted) return
        interrupted = true
        reader?.cancel()
        runtime.interruptPlayback(this)
    }

    @SuppressLint("MissingPermission") // Activity requests RECORD_AUDIO before the system consent dialog.
    suspend fun start(session: String, offset: Long, accept: (AudioChunk) -> Unit) {
        check(!interrupted)
        val config = AudioPlaybackCaptureConfiguration.Builder(projection).apply {
            playbackUsages.forEach { addMatchingUsage(it) }
        }.build()
        val format = AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val record = withContext(Dispatchers.IO) {
            val input = AudioRecord.Builder().setAudioPlaybackCaptureConfig(config).setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(16000, AudioRecord.getMinBufferSize(16000, format.channelMask, format.encoding))).build()
            try {
                input.startRecording()
                check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                input
            } catch (failure: Exception) { input.release(); throw failure }
        }
        reader = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                yield()
                val buffer = ShortArray(1600)
                var position = offset
                while (isActive) {
                    val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0)
                    if (count == 0) { delay(20); continue }
                    accept(AudioChunk(session, position, 16000, FloatArray(count) { buffer[it] / 32768f }))
                    position += count
                }
            } catch (_: Exception) {
                if (isActive) Handler(Looper.getMainLooper()).post { interrupt() }
            } finally { record.release() }
        }
        check(!interrupted)
    }

    suspend fun finish() {
        interrupted = true
        reader?.cancelAndJoin()
        runCatching { projection.unregisterCallback(callback) }
        runCatching { projection.stop() }
        release()
    }
}
