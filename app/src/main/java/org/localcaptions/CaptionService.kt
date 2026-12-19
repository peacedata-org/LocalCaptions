package org.localcaptions

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo

class CaptionService : Service() {
    companion object {
        private const val CHANNEL = "captions"
    }
    private var session: CaptionRuntime.G2Session? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            val active = session
            session = null
            if (active == null) stopSelf(startId) else active.finish(disable = true) {
                captions.release()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Субтитры", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CaptionService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Пара слов · Even G2").setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить очки", stop).build()).build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        if (session == null) {
            val runtime = captions.acquire { CaptionRuntime(application) }
            session = runtime.G2Session().also { it.start(intent == null) { stopSelf(startId) } }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        session?.finish(disable = false) { captions.release() }
        session = null
        super.onDestroy()
    }
}
