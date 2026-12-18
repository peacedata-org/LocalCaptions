package org.localcaptions

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo

class CaptionService : Service() {
    companion object {
        private const val CHANNEL = "captions"
        var stopListening: (() -> Unit)? = null
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || stopListening == null) {
            stopListening?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Субтитры", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CaptionService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Пара слов слушает").setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build()).build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        stopListening?.invoke()
        super.onDestroy()
    }
}
