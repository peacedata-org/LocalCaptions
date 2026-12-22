package org.localcaptions.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import org.localcaptions.BuildConfig
import org.localcaptions.CaptionsViewModel
import org.localcaptions.Release
import org.localcaptions.UpdatePlan
import org.localcaptions.core.automaticCheckDue
import org.localcaptions.fetchUpdateManifest
import org.localcaptions.fetchUpdateRange
import org.localcaptions.installUpdate
import org.localcaptions.latestRelease
import org.localcaptions.planUpdate
import org.localcaptions.reconstructUpdate
import org.localcaptions.releasePage

internal val AppUiState.updateIdle get() = !listening && !paused && !busy && loading == null &&
    enrollment == null && !reportRecording && !devicePlayback && !dictation && !g2Audio && !g2Enabled && !phoneFallback

internal fun canDownloadParts(downloadBytes: Long, size: Long) = downloadBytes in 1L until size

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

    var plan by mutableStateOf<UpdatePlan?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var progress by mutableLongStateOf(0L)
        private set
    @Volatile private var live: StateFlow<AppUiState>? = null
    private val app get() = getApplication<Application>()
    private val installed get() = File(app.applicationInfo.sourceDir)
    private fun output(plan: UpdatePlan) = File(app.cacheDir, "updates/paraslov-v${plan.version}.apk")

    fun bind(states: StateFlow<AppUiState>?) {
        live = states
        if (!idle()) stop()
    }

    private fun idle() = live?.value?.updateIdle == true

    fun allowAutomatic(value: Boolean) {
        automatic = value
        prefs.edit().putBoolean("automatic", value).apply()
    }

    fun onOpen(state: AppUiState) {
        val last = if (prefs.contains("last")) prefs.getLong("last", 0) else null
        if (plan == null && automaticCheckDue(automatic, state.updateIdle, last, System.currentTimeMillis())) checkNow()
    }

    fun stop() {
        request?.cancel()
    }

    private fun request(failure: String, action: suspend () -> Unit) {
        if (checking || !idle()) return
        message = ""
        request = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (_: SocketTimeoutException) {
                message = "Сервер не ответил вовремя. Повторите позже."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = failure
            } finally {
                if (!isActive) message = "Действие отменено."
                request = null
            }
        }
        request?.start()
    }

    fun checkNow() = request("Не удалось проверить обновления. Проверьте подключение или повторите позже.") {
        prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        plan = null
        ready = false
        release = null
        release = runInterruptible(Dispatchers.IO) { latestRelease() }
        if (release == null) message = "Новых стабильных версий нет."
    }

    fun measure(target: Release) {
        val size = target.bytes ?: return
        if (BuildConfig.DEBUG || target !== release || plan != null) return
        request("Не удалось получить или проверить описание APK. Полную версию можно скачать на GitHub.") {
            val result = runInterruptible(Dispatchers.IO) {
                val manifest = fetchUpdateManifest(target.version)
                if (!idle()) throw CancellationException()
                planUpdate(installed, manifest, target.version, size, BuildConfig.VERSION_CODE.toLong())
            }
            if (!canDownloadParts(result.downloadBytes, size)) message = "Нужен весь APK. Его можно скачать на GitHub."
            else plan = result
        }
    }

    fun download(target: UpdatePlan) {
        if (target !== plan || ready) return
        request("Не удалось собрать или проверить APK. Повторите попытку или откройте GitHub.") {
            progress = 0
            val job = currentCoroutineContext().job
            val apk = output(target)
            fun guard() {
                job.ensureActive()
                if (!idle()) throw CancellationException()
            }
            try {
                ready = runInterruptible(Dispatchers.IO) {
                    guard()
                    apk.parentFile!!.mkdirs()
                    apk.delete()
                    if (app.cacheDir.usableSpace < target.size) return@runInterruptible false
                    reconstructUpdate(target, installed, apk, { start, end ->
                        guard()
                        fetchUpdateRange(target.version, start, end, target.size)
                    }) { bytes ->
                        guard()
                        progress = bytes
                    }
                    guard()
                    true
                }
                if (!ready) message = "Недостаточно места. Освободите место для полного APK."
            } finally {
                if (!ready) withContext(NonCancellable + Dispatchers.IO) { apk.delete() }
            }
        }
    }

    fun install(activity: ComponentActivity, target: UpdatePlan) {
        fun allowed() = idle() && ready && target === plan &&
            activity.lifecycle.currentState == Lifecycle.State.RESUMED
        if (!allowed()) return
        request("Не удалось начать установку. Проверьте разрешение или скачайте обновление заново.") {
            val permitted = withContext(Dispatchers.IO) { activity.packageManager.canRequestPackageInstalls() }
            if (!allowed()) throw CancellationException()
            if (!permitted) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.packageName)))
                message = "Разрешите установку из этого источника, вернитесь и снова нажмите «Установить»."
            } else installUpdate(activity, output(target), target, ::allowed)
        }
    }
}

@Composable
internal fun CheckOnOpen(resumed: Boolean, state: AppUiState, updates: Updates = viewModel()) {
    val current by rememberUpdatedState(state)
    val states = viewModel<CaptionsViewModel>().state
    DisposableEffect(resumed, states, updates) {
        updates.bind(if (resumed) states else null)
        onDispose { updates.bind(null) }
    }
    LaunchedEffect(resumed) {
        if (resumed) {
            delay(2000) // Let automatic microphone startup take priority.
            updates.onOpen(current)
        }
    }
    LaunchedEffect(states, updates) {
        states.collect { if (!it.updateIdle) updates.stop() }
    }
}

@Composable
private fun PartialUpdate(updates: Updates, release: Release, idle: Boolean) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? ComponentActivity
    val plan = updates.plan
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    when {
        updates.checking -> {
            if (updates.ready) Text("Готовим установку…")
            else if (plan == null) Text("Проверяем размер обновления…")
            else {
                val bytes = updates.progress
                LinearProgressIndicator(progress = { bytes.toFloat() / plan.downloadBytes.coerceAtLeast(1) })
                Text(if (bytes >= plan.downloadBytes) "Проверяем APK…"
                    else "Загружено: " + size(bytes) + " из " + size(plan.downloadBytes))
            }
            OutlinedButton(onClick = updates::stop) { Text("Отмена") }
        }
        plan == null -> {
            Text("Для расчёта размера приложение запросит у GitHub описание файлов без загрузки APK. GitHub увидит ваш IP-адрес.")
            OutlinedButton(enabled = idle, onClick = { updates.measure(release) }) {
                Text("Проверить размер обновления")
            }
        }
        !updates.ready -> {
            Text("Приложение загрузит части APK с GitHub. Не закрывайте приложение до конца загрузки.")
            Button(enabled = idle, onClick = { updates.download(plan) }) {
                Text("Скачать " + size(plan.downloadBytes))
            }
        }
        else -> {
            Text("Обновление готово. Android может попросить разрешение на установку.")
            Button(enabled = idle && activity != null, onClick = { activity?.let { updates.install(it, plan) } }) {
                Text("Установить")
            }
        }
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
    OutlinedButton(enabled = state.updateIdle && !updates.checking, onClick = { confirm = false }) {
        Text(if (updates.checking && updates.release == null) "Проверяем…" else "Проверить обновления")
    }
    if (!state.updateIdle) Text(if (state.g2Enabled) "Для обновления отключите очки." else "Проверка доступна, когда приложение свободно.")
    confirm?.let { auto ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(if (auto) "Включить автоматические проверки?" else "Проверить один раз?") },
            text = { Text("Приложение запросит сведения о последней версии у GitHub. GitHub увидит ваш IP-адрес. Звук, тексты и контакты не передаются. APK не скачивается.") },
            confirmButton = { TextButton(enabled = auto || state.updateIdle, onClick = {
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
        else if (release.bytes != null) PartialUpdate(updates, release, state.updateIdle)
        OutlinedButton(enabled = !updates.checking, onClick = {
            pageError = runCatching { context.startActivity(releasePage(release.version)) }.isFailure
        }) { Text("Открыть страницу версии на GitHub") }
        if (pageError) Text("Не удалось открыть страницу.")
    }
}
