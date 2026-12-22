package org.localcaptions

import android.Manifest
import android.Manifest.permission.POST_NOTIFICATIONS
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.content.Intent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import org.localcaptions.ui.ModelLoading
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.core.view.WindowCompat
import org.localcaptions.core.ThemeMode
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.localcaptions.ui.CaptionsApp
import org.localcaptions.ui.Onboarding
import org.localcaptions.ui.PHONE_CHOICE
import org.localcaptions.ui.ReleaseNotice
import org.localcaptions.ui.WhatsNew
import org.localcaptions.ui.calmColors
import androidx.compose.material3.MaterialTheme

class MainActivity : ComponentActivity() {
    private val model: CaptionsViewModel by viewModels()
    private var pendingMicrophone: (() -> Unit)? = null
    private var resumed by mutableStateOf(false)
    private var offerSettings by mutableStateOf(false)
    private var pendingBluetooth: (() -> Unit)? = null
    private var phoneChoice by mutableStateOf<Boolean?>(null)
    private fun savePhoneChoice(enabled: Boolean) {
        getPreferences(MODE_PRIVATE).edit().putBoolean(PHONE_CHOICE, enabled).apply()
        phoneChoice = enabled
        if (!enabled) model.disablePhoneBackground()
    }
    private val phoneNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enablePhone() else offerSettings = true
    }
    private fun requestPhoneBackground() {
        val choices = getPreferences(MODE_PRIVATE)
        when {
            checkSelfPermission(POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED -> enablePhone()
            choices.getBoolean(POST_NOTIFICATIONS, false) && !shouldShowRequestPermissionRationale(POST_NOTIFICATIONS) -> offerSettings = true
            else -> {
                choices.edit().putBoolean(POST_NOTIFICATIONS, true).apply()
                phoneNotifications.launch(POST_NOTIFICATIONS)
            }
        }
    }
    private fun enablePhone() {
        if (!runCatching { PhoneCaptionService.prepareChannel(this) }.getOrDefault(false)) {
            offerSettings = true
            return
        }
        savePhoneChoice(true)
    }
    private fun withMicrophone(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
        else { pendingMicrophone = action; request.launch(Manifest.permission.RECORD_AUDIO) }
    }
    private val reportNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.enableBackgroundReport()
        else model.showError("Запись не включена. Для записи в фоне нужны уведомления. Можно выбрать запись только на экране.")
    }
    private val requestBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingBluetooth; pendingBluetooth = null
        if (granted) pending?.invoke() else model.showError("Без разрешения на подключение Bluetooth нельзя использовать микрофон гарнитуры.")
    }
    private fun withBluetoothPermission(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) action()
        else { pendingBluetooth = action; requestBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT) }
    }
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingMicrophone; pendingMicrophone = null
        if (granted) pending?.invoke() else model.showError("Без разрешения на микрофон субтитры не смогут услышать речь. Разрешение запрашивается только для записи.")
    }
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (!model.consumePlaybackRequest()) return@registerForActivityResult
        val grant = result.data
        if (result.resultCode != RESULT_OK || grant == null) {
            model.showError("Доступ к звуку устройства отменён.")
        } else runCatching {
            startForegroundService(Intent(this, PlaybackService::class.java).putExtra("grant", grant))
        }.onFailure { model.showError("Не удалось запустить звук устройства.") }
    }
    private fun askProjection() {
        runCatching {
            projection.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .createScreenCaptureIntent())
        }.onFailure {
            model.consumePlaybackRequest()
            model.showError("Не удалось запросить доступ к звуку устройства.")
        }
    }
    private val playbackPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) askProjection() else {
            model.consumePlaybackRequest()
            model.showError("Для звука устройства Android требует разрешение на запись аудио.")
        }
    }
    private fun requestPlayback() {
        if (!model.requestPlayback()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askProjection()
        else playbackPermission.launch(Manifest.permission.RECORD_AUDIO)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        var firstComposition = false
        splash.setKeepOnScreenCondition { !firstComposition }
        if (BuildConfig.DEBUG) model.debugInputWav = intent.getStringExtra("debugInputWav")
        val notice = ReleaseNotice(getSharedPreferences("release-notice", MODE_PRIVATE))
        val info = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        val updated = info.lastUpdateTime > info.firstInstallTime
        val pending = notice.pending(BuildConfig.VERSION_CODE, updated)
        offerSettings = savedInstanceState?.getBoolean("offerSettings") == true
        setContent {
            var showNews by remember { mutableStateOf(pending) }
            val state by model.state.collectAsStateWithLifecycle()
            val dark = when (state.preferences.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }
            SideEffect {
                firstComposition = true
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            DisposableEffect(state.npu.status, state.listening, state.enrollment?.recording, state.preferences.keepScreenOn) {
                if (state.npu.status == org.localcaptions.core.NpuStatus.PREPARING || (state.listening || state.enrollment?.recording == true) && state.preferences.keepScreenOn)
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
            val actions = model.actions(::withMicrophone)
            if (!state.preferencesLoaded) {
                MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) { ModelLoading() }
                return@setContent
            }
            if (!updated && !state.preferences.onboardingComplete && !(BuildConfig.DEBUG && model.debugInputWav != null)) {
                MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) { Onboarding(state, actions) }
                return@setContent
            }
            if (showNews && !state.listening && !state.paused && state.enrollment == null && model.debugInputWav == null) {
                MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) {
                    androidx.compose.material3.Surface(modifier = androidx.compose.ui.Modifier.fillMaxSize()) { }
                    WhatsNew {
                        notice.acknowledge(BuildConfig.VERSION_CODE)
                        showNews = false
                    }
                }
                return@setContent
            }
            org.localcaptions.ui.CheckOnOpen(resumed, state)
            val continuePhone = phoneChoice ?: remember { getPreferences(MODE_PRIVATE).getBoolean(PHONE_CHOICE, false) }
            LaunchedEffect(resumed, continuePhone, state.listening, state.busy, state.paused, state.devicePlayback, state.g2Enabled, state.enrollment != null) {
                if (resumed && continuePhone) {
                    if (!PhoneCaptionService.notificationsEnabled(this@MainActivity)) {
                        savePhoneChoice(false)
                        offerSettings = true
                    } else model.startPhone(this@MainActivity)
                }
            }
            if (offerSettings) MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) {
                AlertDialog(
                    onDismissRequest = { offerSettings = false },
                    title = { Text("Для работы в фоне нужны уведомления") },
                    text = { Text("Разрешите уведомления «Разговор с микрофона», затем снова выберите «Продолжать разговор в других приложениях».") },
                    confirmButton = { TextButton(onClick = {
                        offerSettings = false
                        runCatching { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                            .onFailure { model.showError("Не удалось открыть настройки уведомлений.") }
                    }) { Text("Открыть настройки") } },
                    dismissButton = { TextButton(onClick = { offerSettings = false }) { Text("Не сейчас") } },
                )
            }
            CaptionsApp(state.copy(continuePhone = continuePhone), actions.copy(onDevicePlayback = ::requestPlayback,
                onReportBackground = {
                    if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
                        model.enableBackgroundReport()
                    else reportNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
                onPhoneBackground = { if (continuePhone) savePhoneChoice(false) else requestPhoneBackground() },
                onStart = if (state.devicePlayback) ::requestPlayback else actions.onStart, onShareReport = { minutes, parts ->
                lifecycleScope.launch {
                    val send = model.report(minutes, parts) ?: return@launch
                    if (resumed) runCatching { startActivity(Intent.createChooser(send, "Отправить отчёт")) }
                        .onFailure { model.showError("Не удалось открыть список приложений для отправки.") }
                }
            }, onInput = { id ->
                if (state.inputs.any { it.id == id && it.bluetooth }) withBluetoothPermission { actions.onInput(id) }
                else actions.onInput(id)
            }), resumed = resumed, onAutoStart = {
                when {
                    model.blockAutoMic && !state.preferences.g2Enabled -> Unit
                    BuildConfig.DEBUG && model.debugInputWav != null -> model.autoStart()
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> model.autoStart()
                    // Missing permission: only an explicit capture action may ask again.
                    else -> Unit
                }
            })
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("offerSettings", offerSettings)
        super.onSaveInstanceState(outState)
    }
    override fun onResume() { super.onResume(); model.onForeground(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) model.onBackground() }
}
