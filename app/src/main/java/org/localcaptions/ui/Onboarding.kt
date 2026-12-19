package org.localcaptions.ui

import android.Manifest.permission.RECORD_AUDIO
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.provider.Settings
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

private enum class Step { Hello, Mic, Size, Result }

@Composable
internal fun Onboarding(state: AppUiState, actions: AppActions) {
    var step by rememberSaveable { mutableStateOf(Step.Hello) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    val activity = checkNotNull(LocalActivity.current)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) step = Step.Size else denied = true
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) step = Step.Size
    }
    val status = state.npu.status
    val preparing = status == NpuStatus.PREPARING
    LaunchedEffect(step, state.busy) {
        if (step == Step.Size && !state.busy && status == NpuStatus.NOT_READY) actions.onPrepareNpu()
    }
    LaunchedEffect(leaving, preparing) { if (leaving && !preparing) actions.onFinishOnboarding() }
    state.enrollment?.let { EnrollmentDialog(it, state.contacts.firstOrNull { c -> c.id == it.contactId }, actions) }
    val colors = MaterialTheme.colorScheme
    val (title, description) = when (step) {
        Step.Hello -> "Читайте, что говорят рядом" to "Телефон показывает речь крупным текстом даже без интернета."
        Step.Mic -> "Доступ к микрофону" to "Чтобы показать речь текстом, приложению нужно её услышать."
        Step.Size -> "Размер субтитров" to "Выберите, как вам удобнее читать."
        Step.Result -> when (status) {
            NpuStatus.PREPARING -> "Готовим распознавание" to "После этой разовой настройки телефон будет быстрее распознавать речь и тратить меньше заряда."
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
                    if (step == Step.Result && !preparing) Surface(shape = CircleShape) {
                        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) { Text(if (status == NpuStatus.READY) "✓" else "↻", fontSize = 26.sp) }
                    }
                    if (step == Step.Result && !preparing) Spacer(Modifier.height(22.dp))
                    Text(title, Modifier.semantics { heading() }, fontSize = 36.sp, lineHeight = 39.sp, letterSpacing = (-1.6).sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(15.dp))
                    Text(description, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                    if (step != Step.Result || preparing) {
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
                    if (step == Step.Size) {
                        Spacer(Modifier.height(16.dp))
                        Text("Запишите свой голос, чтобы приложение отличало вас от собеседников. Это необязательно.")
                        OutlinedButton(onClick = { actions.recordOwner(state) }, enabled = !state.busy) { Text("Мой голос") }
                        state.error?.let { Text(it) }
                    }
                    if (step == Step.Result && preparing) {
                        Spacer(Modifier.height(16.dp)); Text("Не закрывайте приложение. По возможности подключите зарядку.", color = colors.onSurfaceVariant)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val openSettings = denied && !activity.shouldShowRequestPermissionRationale(RECORD_AUDIO)
                val label = when (step) {
                    Step.Mic -> if (openSettings) "Открыть настройки" else if (denied) "Запросить ещё раз" else "Разрешить микрофон"
                    Step.Size -> "Начать слушать"
                    Step.Result -> if (preparing) "Сделать позже" else "Продолжить"
                    Step.Hello -> "Продолжить"
                }
                val hint = when {
                    step == Step.Mic && denied -> "Без доступа к микрофону субтитры не появятся."
                    step == Step.Result && preparing -> "Можно продолжить без подготовки и вернуться к ней в настройках."
                    step == Step.Result && status == NpuStatus.ERROR -> "Повторить подготовку можно в настройках."
                    else -> null
                }
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(13.dp),
                    enabled = !leaving && !(step == Step.Size && status == NpuStatus.NOT_READY),
                    colors = if (step == Step.Result && preparing) ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.onSurface) else ButtonDefaults.buttonColors(),
                    onClick = { when (step) {
                        Step.Hello -> step = Step.Mic
                        Step.Mic -> if (activity.checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) step = Step.Size
                            else if (openSettings) settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
                            else permission.launch(RECORD_AUDIO)
                        Step.Size -> if (status == NpuStatus.UNSUPPORTED) leaving = true else step = Step.Result
                        Step.Result -> { leaving = true; if (preparing) actions.onCancelNpu() }
                    } }) { Text(label, fontSize = 18.sp) }
                hint?.let { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
