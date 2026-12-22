package org.localcaptions

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.localcaptions.ui.g2NotificationInput

class CaptionService : Service() {
    companion object {
        internal const val CHANNEL = "captions"
    }
    private val scope = MainScope()
    private var diagnostics: G2DeviceObserver? = null
    private var updates: Job? = null
    private var session: CaptionRuntime.G2Session? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            diagnostics?.stop(requested = true)
            diagnostics = null
            updates?.cancel()
            val active = session
            session = null
            if (active == null) stopSelf(startId) else active.finish(disable = true) {
                captions.release()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (session != null) return START_STICKY
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Субтитры", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CaptionService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Пара слов · Even G2").setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить очки", stop).build())
            .setOnlyAlertOnce(true)
        fun show(status: String?) {
            startForeground(1, notification.setContentText(status).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }
        show("Ожидание звука с очков")
        val runtime = captions.acquire { CaptionRuntime(application) }
        diagnostics = G2DeviceObserver(this, runtime::logDeviceEvent).also {
            it.start(scope, stickyRestart = intent == null)
        }
        updates = scope.launch {
            runtime.state.map { state ->
                val report = if (state.reportBackground && state.listening) "Запись для отчёта включена" else null
                listOfNotNull(state.g2NotificationInput, report).joinToString(" · ")
            }.distinctUntilChanged().collect { status ->
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                    getSystemService(NotificationManager::class.java).notify(1, notification.setContentText(status).build())
            }
        }
        session = runtime.G2Session().also { it.start(intent == null) { stopSelf(startId) } }
        return START_STICKY
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        diagnostics?.taskRemoved()
        super.onTaskRemoved(rootIntent)
    }
    override fun onDestroy() {
        diagnostics?.stop(requested = false)
        diagnostics = null
        scope.cancel()
        session?.finish(disable = false) { captions.release() }
        session = null
        super.onDestroy()
    }
}
