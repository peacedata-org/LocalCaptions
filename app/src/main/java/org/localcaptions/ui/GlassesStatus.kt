package org.localcaptions.ui

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.*
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.localcaptions.core.G2Status
import org.localcaptions.core.g2Status

data class GlassesStatus(val status: G2Status, val unchecked: Boolean) {
    val audio get() = status == G2Status.AUDIO
    val label get() = when (status) {
        G2Status.OFF -> "Bluetooth выключен"
        G2Status.MISSING -> "Очки не подключены к телефону"
        G2Status.WAITING -> "Ждём плагин в Even"
        G2Status.AUDIO -> "Подключено · идёт звук"
        G2Status.SILENT -> "Подключено · нет звука"
    }
}

internal fun Context.openEven() {
    try {
        // Use the system launcher entry point, even when Even isn't visible to package queries.
        packageManager.getLaunchIntentSenderForPackage("com.even.sg").sendIntent(this, 0, null, null, null)
    } catch (_: IntentSender.SendIntentException) {
        android.widget.Toast.makeText(this, "Не удалось открыть Even. Проверьте, что приложение установлено.", android.widget.Toast.LENGTH_LONG).show()
    }
}

@Composable
internal fun GlassesHint(glasses: GlassesStatus) {
    val context = LocalContext.current
    if (glasses.status == G2Status.OFF) {
        TextButton({ context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) { Text("Настройки Bluetooth") }
        return
    }
    if (glasses.status == G2Status.WAITING) Text("Откройте Even → плагин «Пара слов»")
    if (glasses.unchecked) Text("Без разрешения Bluetooth не можем проверить подключение очков.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun glassesStatus(resumed: Boolean, actions: AppActions): GlassesStatus {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(BluetoothManager::class.java) }
    var enabled by remember { mutableStateOf(manager?.adapter?.isEnabled == true) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { }
    val current by rememberUpdatedState(actions)
    var result by remember { mutableStateOf(GlassesStatus(g2Status(enabled, null, null), false)) }
    if (resumed) DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                enabled = manager?.adapter?.isEnabled == true
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        enabled = manager?.adapter?.isEnabled == true
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(resumed, enabled) {
        while (resumed) {
            val found = if (!enabled || manager == null) null
            else if (context.checkSelfPermission(BLUETOOTH_CONNECT) != PERMISSION_GRANTED) {
                if (!asked) {
                    asked = true
                    permission.launch(BLUETOOTH_CONNECT)
                }
                null
            } else withContext(Dispatchers.IO) {
                try {
                    manager.adapter.bondedDevices.any { it.name?.startsWith("Even G2") == true } ||
                        manager.getConnectedDevices(BluetoothProfile.GATT).any { it.name?.startsWith("Even G2") == true }
                } catch (_: SecurityException) { null }
            }
            result = GlassesStatus(g2Status(enabled, found, current.g2FrameAgeMs()), found == null)
            delay(1_000)
        }
    }
    return result
}
