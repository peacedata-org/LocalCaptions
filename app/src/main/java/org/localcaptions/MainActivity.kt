package org.localcaptions

import android.Manifest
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
import androidx.core.view.WindowCompat
import org.localcaptions.core.ThemeMode
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.localcaptions.ui.CaptionsApp
import org.localcaptions.ui.Onboarding
import org.localcaptions.ui.calmColors
import androidx.compose.material3.MaterialTheme

class MainActivity : ComponentActivity() {
    private val model: CaptionsViewModel by viewModels()
    private var pendingMicrophone: (() -> Unit)? = null
    private var resumed by mutableStateOf(false)
    private var requestedAutomatically = false
    private var pendingBluetooth: (() -> Unit)? = null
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
    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        var firstComposition = false
        splash.setKeepOnScreenCondition { !firstComposition }
        if (BuildConfig.DEBUG) model.debugInputWav = intent.getStringExtra("debugInputWav")
        setContent {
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
            val actions = model.actions { action ->
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
                else { pendingMicrophone = action; request.launch(Manifest.permission.RECORD_AUDIO) }
            }
            if (!state.preferencesLoaded) {
                MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) { ModelLoading() }
                return@setContent
            }
            if (!state.preferences.onboardingComplete && !(BuildConfig.DEBUG && model.debugInputWav != null)) {
                MaterialTheme(colorScheme = remember(dark) { calmColors(dark) }) { Onboarding(state, actions) }
                return@setContent
            }
            CaptionsApp(state, actions.copy(onShareReport = { minutes, parts ->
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
                    BuildConfig.DEBUG && model.debugInputWav != null -> model.autoStart()
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> model.autoStart()
                    !requestedAutomatically && pendingMicrophone == null -> {
                        requestedAutomatically = true
                        pendingMicrophone = { model.autoStart() }
                        request.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            })
        }
    }
    override fun onResume() { super.onResume(); model.onForeground(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) model.onBackground() }
}
