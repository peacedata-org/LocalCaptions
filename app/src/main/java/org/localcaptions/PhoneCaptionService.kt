package org.localcaptions

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo

/** Holds an already open microphone; no command can start capture or recreate a runtime. */
class PhoneCaptionService : Service() {
    private var runtime: CaptionRuntime? = null
    private var token: String? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("session")
        val current = captions.current
        if (id == null || current == null || current.phoneRequest != id) {
            if (runtime == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == "pause") {
            current.pausePhone(id)
        } else runCatching {
            check(notificationsEnabled(this))
            val pause = PendingIntent.getService(this, 0,
                Intent(this, PhoneCaptionService::class.java).setAction("pause")
                    .setIdentifier(id).putExtra("session", id), PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Идёт разговор · микрофон включён")
                .setContentText("Субтитры продолжаются в других приложениях")
                .setContentIntent(open).setOngoing(true).setDeleteIntent(pause)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(Notification.Action.Builder(null, "Пауза", pause).build()).build()
            startForeground(3, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            if (runtime == null) runtime = captions.acquire { error("No active conversation") }
            token = id
            current.phoneReady = true
        }.onFailure {
            current.phoneUnavailable()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runtime?.let { active ->
            token?.let(active::pausePhone)
            active.releaseServiceLease()
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "phone-conversation"
        internal fun prepareChannel(context: Context): Boolean {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Разговор с микрофона", NotificationManager.IMPORTANCE_LOW))
            return notificationsEnabled(context)
        }
        internal fun notificationsEnabled(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager.getNotificationChannel(CHANNEL) ?: return false
            return manager.areNotificationsEnabled() && channel.importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}
