package org.localcaptions.ui

import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.localcaptions.R
import org.localcaptions.core.NpuStatus

internal const val PHONE_CHOICE = "continuePhoneConversation"
internal const val CONTINUE_PHONE = "Продолжать разговор в других приложениях"

private enum class Step { Hello, Mic, Notifications, Size, Voice, Saved, Result }

@Composable
internal fun Onboarding(state: AppUiState, actions: AppActions) {
    val activity = checkNotNull(LocalActivity.current)
    val choices = remember(activity) { activity.getPreferences(Context.MODE_PRIVATE) }
    fun granted(name: String) = activity.checkSelfPermission(name) == PERMISSION_GRANTED
    fun nextStep() = when {
        !choices.contains(RECORD_AUDIO) -> Step.Mic
        !choices.contains(PHONE_CHOICE) && !state.preferences.g2Enabled -> Step.Notifications
        else -> Step.Size
    }
    var step by rememberSaveable { mutableStateOf(if (choices.contains(RECORD_AUDIO)) nextStep() else Step.Hello) }
    var waiting by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    var microphone by remember { mutableStateOf(granted(RECORD_AUDIO)) }
    LifecycleResumeEffect(Unit) {
        microphone = granted(RECORD_AUDIO)
        onPauseOrDispose { }
    }
    var denied by rememberSaveable { mutableStateOf(false) }
    fun choosePhone(enabled: Boolean, allowed: Boolean = true) {
        val available = enabled && allowed && runCatching { org.localcaptions.PhoneCaptionService.prepareChannel(activity) }.getOrDefault(false)
        choices.edit().putBoolean(PHONE_CHOICE, available).apply()
        denied = enabled && !available
        step = nextStep()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        waiting = false
        microphone = granted(RECORD_AUDIO)
        if (step == Step.Notifications) choosePhone(true, it) else step = nextStep()
    }
    fun decide(name: String, ask: Boolean) {
        if (waiting) return
        val launch = ask && !granted(name)
        choices.edit().putBoolean(name, launch).apply()
        if (launch) {
            waiting = true
            permission.launch(name)
        } else if (name == POST_NOTIFICATIONS) choosePhone(ask) else step = nextStep()
    }
    val status = state.npu.status
    val preparing = status == NpuStatus.PREPARING
    val owner = state.contacts.firstOrNull { it.isSelf }
    val hasVoice = (state.profileCounts[owner?.id] ?: 0) > 0
    val enrollment = state.enrollment
    fun advance() {
        if (status == NpuStatus.UNSUPPORTED) leaving = true else step = Step.Result
    }
    // NPU compilation and recording share the runtime operations lock.
    val offerVoice = microphone && !hasVoice
    val prepare = step == Step.Result || (step == Step.Size && !offerVoice)
    LaunchedEffect(prepare, state.busy, leaving) {
        if (prepare && !leaving && !state.busy && status == NpuStatus.NOT_READY) actions.onPrepareNpu()
    }
    LaunchedEffect(leaving, preparing) { if (leaving && !preparing) actions.onFinishOnboarding() }
    val saved = enrollment?.saved == true && !enrollment.isProbe && !enrollment.calibrating && enrollment.contactId == owner?.id
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(step, enrollment == null, saved, offerVoice) {
        when (step) {
            Step.Voice -> if (saved) step = Step.Saved else if (enrollment == null && !offerVoice) advance()
            Step.Saved -> if (enrollment != null) actions.onCancelEnrollment() else {
                kotlinx.coroutines.delay(accessibility?.calculateRecommendedTimeoutMillis(2200L, containsText = true) ?: 2200L)
                advance()
            }
            else -> Unit
        }
    }
    if (enrollment != null && !saved) EnrollmentDialog(enrollment, state.contacts.firstOrNull { it.id == enrollment.contactId }, actions)
    val colors = MaterialTheme.colorScheme
    val (title, description) = when (step) {
        Step.Hello -> "Читайте, что говорят рядом" to "Телефон показывает речь крупным текстом даже без интернета."
        Step.Mic -> "Доступ к микрофону" to "Микрофон нужен, чтобы превращать речь рядом в субтитры."
        Step.Notifications -> "Уведомления" to "Если продолжить разговор в другом приложении, микрофон останется включён. В уведомлении можно нажать «Пауза»."
        Step.Size -> "Размер субтитров" to "Выберите, как вам удобнее читать."
        Step.Voice -> "Мой голос" to "Прочитайте несколько фраз вслух, чтобы приложение отличало вашу речь от речи собеседников."
        Step.Saved -> "Ваш голос сохранён" to "Теперь приложение сможет узнавать вашу речь."
        Step.Result -> when (status) {
            NpuStatus.NOT_READY, NpuStatus.PREPARING -> "Готовим распознавание" to "После этой разовой настройки телефон будет быстрее распознавать речь и тратить меньше заряда."
            NpuStatus.READY -> "Готово" to "Телефон настроен. В следующий раз ждать не придётся."
            else -> "Не получилось" to "Приложение будет работать как обычно."
        }
    }
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 53.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Пара слов", Modifier.weight(1f), fontSize = 21.sp)
                Text("Первый запуск", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            }
            HorizontalDivider()
            key(step, title) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 32.dp)) {
                    if (step == Step.Saved) Text("✓", fontSize = 42.sp)
                    if (step == Step.Result && !preparing && status != NpuStatus.NOT_READY) Surface(shape = CircleShape) {
                        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) { Text(if (status == NpuStatus.READY) "✓" else "↻", fontSize = 26.sp) }
                    }
                    if (step == Step.Result && !preparing) Spacer(Modifier.height(22.dp))
                    Text(title, Modifier.semantics { heading(); if (step == Step.Saved) liveRegion = LiveRegionMode.Polite }, fontSize = 36.sp, lineHeight = 39.sp, letterSpacing = (-1.6).sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(15.dp))
                    Text(description, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                    if (step != Step.Saved && (step != Step.Result || preparing)) {
                        Spacer(Modifier.height(26.dp))
                        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                when (step) {
                                    Step.Hello, Step.Size -> {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Glyph(R.drawable.reader_type); Text("Пример субтитров")
                                        }
                                        val size = if (step == Step.Size) state.preferences.textSizeSp else 32
                                        val dark = colors.background.luminance() < 0.5f
                                        Text(if (step == Step.Size) buildAnnotatedString { append("Сядем у окна?\nТам тихо.") } else buildAnnotatedString {
                                            withStyle(SpanStyle(background = Color(if (dark) 0xFF303E4D else 0xFFDFE6EE))) { append("Сядем у окна?") }; append('\n')
                                            withStyle(SpanStyle(background = Color(if (dark) 0xFF473A31 else 0xFFECDFD3))) { append("Да, там тихо.") }
                                        }, fontSize = size.sp, lineHeight = (size * 1.4f).sp)
                                        if (step == Step.Size) {
                                            HorizontalDivider()
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                CaptionSizeControls(size, actions.onTextSize)
                                            }
                                        }
                                    }
                                    Step.Mic -> { Text("Только на телефоне"); Text("Звук и текст не отправляются автоматически.", color = colors.onSurfaceVariant) }
                                    Step.Notifications -> Text("Для этого нужны уведомления. Выбор можно изменить в меню «Собеседники».")
                                    Step.Voice -> Text("Образец останется на телефоне. Можно пропустить этот шаг и записать голос позже.")
                                    Step.Saved -> Unit
                                    Step.Result -> {
                                        Text("Прошло времени")
                                        val seconds = state.npu.elapsedSeconds
                                        Text("${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}", fontSize = 60.sp, lineHeight = 66.sp)
                                        Text("Обычно 2–3 минуты", color = colors.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    if (step == Step.Voice) state.error?.let { Text(it) }
                    if (step == Step.Result && preparing) {
                        Spacer(Modifier.height(16.dp)); Text("Не закрывайте приложение. По возможности подключите зарядку.", color = colors.onSurfaceVariant)
                    }
                }
            }
            if (step != Step.Saved) Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val label = when (step) {
                    Step.Mic -> if (microphone) "Продолжить" else "Разрешить микрофон"
                    Step.Notifications -> CONTINUE_PHONE
                    Step.Voice -> "Записать голос"
                    Step.Size, Step.Saved -> "Продолжить"
                    Step.Result -> if (preparing) "Сделать позже" else "Продолжить"
                    Step.Hello -> "Продолжить"
                }
                val hint = when {
                    step == Step.Size && denied -> "Уведомления отключены. Разговор будет идти только на экране приложения. Изменить это можно в меню «Собеседники»."
                    step == Step.Result && preparing -> "Можно продолжить без подготовки и вернуться к ней в настройках."
                    step == Step.Result && status == NpuStatus.ERROR -> "Повторить подготовку можно в настройках."
                    else -> null
                }
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(13.dp),
                    enabled = !waiting && !leaving && !(step == Step.Size && microphone && state.contactsLoading) &&
                        !(prepare && status == NpuStatus.NOT_READY) &&
                        (step != Step.Voice || (offerVoice && !state.busy && enrollment == null)),
                    colors = if (step == Step.Result && preparing) ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.onSurface) else ButtonDefaults.buttonColors(),
                    onClick = { when (step) {
                        Step.Hello -> step = nextStep()
                        Step.Mic -> decide(RECORD_AUDIO, true)
                        Step.Notifications -> decide(POST_NOTIFICATIONS, true)
                        Step.Size -> if (offerVoice) step = Step.Voice else advance()
                        Step.Voice -> actions.recordOwner(state)
                        Step.Saved -> Unit
                        Step.Result -> { leaving = true; if (preparing) actions.onCancelNpu() }
                    } }) { Text(label, fontSize = 18.sp) }
                if (step == Step.Voice) TextButton(onClick = { advance() }, enabled = !leaving && enrollment == null && !state.busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Пропустить") }
                val name = when (step) {
                    Step.Mic -> RECORD_AUDIO
                    Step.Notifications -> POST_NOTIFICATIONS
                    else -> null
                }
                if (name != null && (name == POST_NOTIFICATIONS || !granted(name))) {
                    TextButton(onClick = { decide(name, false) }, enabled = !waiting, modifier = Modifier.fillMaxWidth()) { Text(if (name == POST_NOTIFICATIONS) "Только на экране" else "Не сейчас") }
                }
                hint?.let { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
