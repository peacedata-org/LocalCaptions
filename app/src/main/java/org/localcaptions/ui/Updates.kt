package org.localcaptions.ui

import android.app.Application
import android.content.Context
import android.text.format.Formatter
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import org.localcaptions.BuildConfig
import org.localcaptions.Release
import org.localcaptions.core.automaticCheckDue
import org.localcaptions.latestRelease
import org.localcaptions.releasePage

private val AppUiState.idle get() = !listening && !paused && !busy && loading == null &&
    enrollment == null && !reportRecording && !devicePlayback && !dictation && !g2Audio

internal class Updates(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    var automatic by mutableStateOf(prefs.getBoolean("automatic", false))
        private set
    var message by mutableStateOf("")
        private set
    var release by mutableStateOf<Release?>(null)
        private set
    private var request by mutableStateOf<Job?>(null)
    val checking get() = request != null

    fun allowAutomatic(value: Boolean) {
        automatic = value
        prefs.edit().putBoolean("automatic", value).apply()
    }

    fun onOpen(state: AppUiState) {
        val last = if (prefs.contains("last")) prefs.getLong("last", 0) else null
        if (automaticCheckDue(automatic, state.idle, last, System.currentTimeMillis())) checkNow()
    }

    fun stop() {
        request?.cancel()
    }

    fun checkNow() {
        if (checking) return
        prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        message = ""
        release = null
        request = viewModelScope.launch {
            try {
                release = runInterruptible(Dispatchers.IO) { latestRelease() }
                if (release == null) message = "Новых стабильных версий нет."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Не удалось проверить обновления. Проверьте подключение или повторите позже."
            } finally {
                request = null
            }
        }
    }
}

@Composable
internal fun CheckOnOpen(resumed: Boolean, state: AppUiState, updates: Updates = viewModel()) {
    val current by rememberUpdatedState(state)
    LaunchedEffect(resumed) {
        if (resumed) {
            delay(2000) // Let automatic microphone startup take priority.
            updates.onOpen(current)
        }
    }
    LaunchedEffect(resumed, state.idle) {
        if (!resumed || !state.idle) updates.stop()
    }
}

@Composable
internal fun UpdateSettings(state: AppUiState, updates: Updates = viewModel()) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf<Boolean?>(null) }
    var pageError by remember { mutableStateOf(false) }
    Text("Обновления", style = MaterialTheme.typography.titleLarge)
    ToggleRow("Проверять автоматически", updates.automatic, {
        if (it) confirm = true else updates.allowAutomatic(false)
    }, "При открытии приложения вне разговора, не чаще раза в сутки.")
    OutlinedButton(enabled = state.idle && !updates.checking, onClick = { confirm = false }) {
        Text(if (updates.checking) "Проверяем…" else "Проверить обновления")
    }
    if (!state.idle) Text("Проверка доступна, когда приложение свободно.")
    confirm?.let { auto ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(if (auto) "Включить автоматические проверки?" else "Проверить один раз?") },
            text = { Text("Приложение запросит сведения о последней версии у GitHub. GitHub увидит ваш IP-адрес. Звук, тексты и контакты не передаются. APK не скачивается.") },
            confirmButton = { TextButton(enabled = auto || state.idle, onClick = {
                confirm = null
                if (auto) updates.allowAutomatic(true) else updates.checkNow()
            }) { Text(if (auto) "Включить" else "Проверить") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Отмена") } })
    }
    if (updates.message.isNotEmpty()) Text(updates.message)
    updates.release?.let { release ->
        Text("Версия " + release.version + (release.bytes?.let { " · APK: " + Formatter.formatFileSize(context, it) }
            ?: " · Размер APK неизвестен"))
        Text(release.changes.ifBlank { "Описание изменений отсутствует." })
        if (BuildConfig.DEBUG) Text("Это debug-сборка. Подпись официального APK отличается: установить его поверх этой сборки нельзя.")
        OutlinedButton(onClick = {
            pageError = runCatching { context.startActivity(releasePage(release.version)) }.isFailure
        }) { Text("Открыть страницу версии на GitHub") }
        if (pageError) Text("Не удалось открыть страницу.")
    }
}
