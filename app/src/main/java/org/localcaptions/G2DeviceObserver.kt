package org.localcaptions

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Owned by one G2 service session, on the main thread. */
internal class G2DeviceObserver(private val context: Context, private val log: (String) -> Unit) {
    private var registered = false
    private var refresh: Job? = null
    private var previous: String? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (registered) sample()
        }
    }

    fun start(scope: CoroutineScope, stickyRestart: Boolean) {
        if (refresh != null) return
        emit("G2 service start stickyRestart=$stickyRestart")
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        registered = runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        if (!registered) emit("G2 service receiver=unavailable")
        sample()
        // Background restrictions and delayed locking have no reliable public broadcast.
        refresh = scope.launch {
            var checks = 0
            while (true) {
                delay(30_000)
                // Keep a baseline even if the user exports only the last 15 minutes.
                if (++checks % 10 == 0) previous = null
                sample()
            }
        }
    }

    fun taskRemoved() {
        emit("G2 service taskRemoved")
        sample()
    }

    fun stop(requested: Boolean) {
        refresh?.cancel() ?: return
        refresh = null
        if (registered) {
            registered = false
            runCatching { context.unregisterReceiver(receiver) }
                .onFailure { emit("G2 service receiver=unregisterFailed") }
        }
        sample()
        previous = null
        emit("G2 service stop requested=$requested")
    }

    private fun sample() {
        fun flag(read: () -> Boolean) = runCatching { read().toString() }.getOrDefault("unknown")
        fun power() = context.getSystemService(PowerManager::class.java)
        val state = "G2 device screenOn=${flag { power().isInteractive }}" +
            " locked=${flag { context.getSystemService(KeyguardManager::class.java).isDeviceLocked }}" +
            " doze=${flag { power().isDeviceIdleMode }}" +
            " backgroundRestricted=${flag { context.getSystemService(ActivityManager::class.java).isBackgroundRestricted }}" +
            " powerSave=${flag { power().isPowerSaveMode }}" +
            " batteryExempt=${flag { power().isIgnoringBatteryOptimizations(context.packageName) }}"
        if (previous != state) {
            previous = state
            emit(state)
        }
    }

    private fun emit(event: String) {
        runCatching { log(event) }
    }
}
