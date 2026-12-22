package org.localcaptions.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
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
    var automatic by mutableStateOf(prefs.getBoolean("automatic", true))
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

    private var automaticRequest = false
    var offer by mutableStateOf<Release?>(null)
        private set

    fun postpone() {
        offer = null
    }

    fun allowAutomatic(value: Boolean) {
        if (!value) {
            if (automaticRequest) stop()
            offer = null
        }
        automatic = value
        prefs.edit().putBoolean("automatic", value).apply()
    }

    suspend fun onOpen(fetch: () -> Release?) {
        val last = if (prefs.contains("last")) prefs.getLong("last", 0) else null
        if (last != null) delay(last + 86_400_000L - System.currentTimeMillis())
        if (plan == null && automaticCheckDue(automatic, idle(), last, System.currentTimeMillis())) {
            checkNow(auto = true, fetch = fetch)
        }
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
                automaticRequest = false
                request = null
            }
        }
        request?.start()
    }

    fun checkNow(auto: Boolean = false, fetch: () -> Release? = ::latestRelease) = request("Не удалось проверить обновления. Проверьте подключение или повторите позже.") {
        automaticRequest = auto
        offer = null
        prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        plan = null
        ready = false
        release = null
        release = runInterruptible(Dispatchers.IO) { fetch() }
        if (auto && automatic && idle()) offer = release
        if (release == null) message = "Новых стабильных версий нет."
    }

    fun measure(target: Release) {
        val size = target.bytes ?: return
        if (BuildConfig.DEBUG || target !== release || plan != null) return
        request("Не удалось узнать размер обновления. Повторите попытку или откройте GitHub.") {
            val result = runInterruptible(Dispatchers.IO) {
                val manifest = fetchUpdateManifest(target.version)
                if (!idle()) throw CancellationException()
                planUpdate(installed, manifest, target.version, size, BuildConfig.VERSION_CODE.toLong())
            }
            if (!canDownloadParts(result.downloadBytes, size)) message = "Нужно скачать приложение целиком. Откройте страницу версии на GitHub."
            else plan = result
        }
    }

    fun download(target: UpdatePlan) {
        if (target !== plan || ready) return
        request("Не удалось подготовить обновление. Повторите попытку или откройте GitHub.") {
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
                if (!ready) message = "Недостаточно места. Освободите место на телефоне и попробуйте снова."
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
    val states = viewModel<CaptionsViewModel>().state
    DisposableEffect(resumed, states, updates) {
        updates.bind(if (resumed) states else null)
        onDispose { updates.bind(null) }
    }
    AutomaticCheck(resumed && state.updateIdle, updates)
    LaunchedEffect(states, updates) {
        states.collect { if (!it.updateIdle) updates.stop() }
    }
}

@Composable
internal fun AutomaticCheck(available: Boolean, updates: Updates, fetch: () -> Release? = ::latestRelease) {
    LaunchedEffect(available, updates, updates.automatic, updates.checking, updates.plan) {
        if (available && updates.automatic && !updates.checking && updates.plan == null) {
            delay(2000) // Let automatic microphone startup take priority.
            updates.onOpen(fetch)
        }
    }
}

@Composable
private fun ReleaseChanges(release: Release) {
    val items = remember(release.changes) {
        release.changes.lines().map { it.trim().removePrefix("- ").trim() }.filter { it.isNotEmpty() }
    }
    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Что нового в версии " + release.version, style = MaterialTheme.typography.titleMedium)
        if (items.isEmpty()) Text("Описание изменений отсутствует.")
        items.forEach { item ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("•")
                Text(item)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdateOffer(release: Release, later: () -> Unit, update: () -> Unit) {
    var details by remember(release) { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        FlowRow(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly) {
            Text("Есть обновление · " + release.version, Modifier.align(androidx.compose.ui.Alignment.CenterVertically))
            TextButton({ details = true }) { Text("Что нового") }
            Button(update) { Text("Обновить") }
            TextButton(later) { Text("Позже") }
        }
    }
    if (details) Dialog(onDismissRequest = { details = false }) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                ReleaseChanges(release)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(update) { Text("Обновить") }
                    TextButton(later) { Text("Позже") }
                }
            }
        }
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
                Text(if (bytes >= plan.downloadBytes) "Проверяем обновление…"
                    else "Загружено: " + size(bytes) + " из " + size(plan.downloadBytes))
            }
            OutlinedButton(onClick = updates::stop) { Text("Отмена") }
        }
        plan == null -> {
            Text("Сначала узнаем размер обновления на GitHub. GitHub увидит ваш IP-адрес.")
            OutlinedButton(enabled = idle, onClick = { updates.measure(release) }) {
                Text("Обновить")
            }
        }
        !updates.ready -> {
            Text("Не закрывайте приложение до конца загрузки с GitHub.")
            Button(enabled = idle, onClick = { updates.download(plan) }) {
                Text("Скачать · " + size(plan.downloadBytes))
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
    var confirm by remember { mutableStateOf(false) }
    Text("Обновления", style = MaterialTheme.typography.titleLarge)
    ToggleRow("Проверять автоматически", updates.automatic, updates::allowAutomatic,
        "Не чаще раза в сутки, когда приложение открыто и нет разговора. GitHub увидит ваш IP-адрес. Загрузка начнётся только после нажатия «Скачать».")
    OutlinedButton(enabled = state.updateIdle && !updates.checking, onClick = { confirm = true }) {
        Text(if (updates.checking && updates.release == null) "Проверяем…" else "Проверить обновления")
    }
    if (!state.updateIdle) Text(if (state.g2Enabled) "Для обновления отключите очки." else "Проверка доступна, когда приложение свободно.")
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text("Проверить один раз?") },
            text = { Text("Приложение запросит сведения о последней версии у GitHub. GitHub увидит ваш IP-адрес. Звук, тексты и контакты не передаются. Обновление не скачивается.") },
            confirmButton = { TextButton(enabled = state.updateIdle, onClick = {
                confirm = false
                updates.checkNow()
            }) { Text("Проверить") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } })
    }
    UpdateDetails(state, updates)
}

@Composable
internal fun UpdateDetails(state: AppUiState, updates: Updates) {
    val context = LocalContext.current
    var pageError by remember { mutableStateOf(false) }
    if (updates.message.isNotEmpty()) Text(updates.message)
    updates.release?.let { release ->
        Text("Версия " + release.version, style = MaterialTheme.typography.titleLarge)
        if (BuildConfig.DEBUG) Text("Тестовую сборку нельзя обновить до официальной версии.")
        else if (release.bytes != null) PartialUpdate(updates, release, state.updateIdle)
        else Text("Размер обновления неизвестен. Откройте страницу версии на GitHub.")
        ReleaseChanges(release)
        OutlinedButton(enabled = !updates.checking, onClick = {
            pageError = runCatching { context.startActivity(releasePage(release.version)) }.isFailure
        }) { Text("Открыть страницу версии на GitHub") }
        if (pageError) Text("Не удалось открыть страницу. Проверьте, что на телефоне есть браузер.")
    }
}
