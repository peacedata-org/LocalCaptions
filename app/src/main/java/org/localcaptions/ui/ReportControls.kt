package org.localcaptions.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.localcaptions.data.ReportPart

@Composable
internal fun ReportBanner(actions: AppActions) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Запись для отчёта включена", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = { actions.onReportRecording(false) }) { Text("Выключить") }
        }
    }
}

private enum class ReportDialog { CHOOSE, ENABLE, CLEAR, PARTIAL }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReportControls(state: AppUiState, actions: AppActions) {
    var dialog by rememberSaveable { mutableStateOf<ReportDialog?>(null) }
    var minutes by rememberSaveable { mutableIntStateOf(60) }
    var parts by rememberSaveable { mutableStateOf(arrayListOf(ReportPart.LOG)) }
    OutlinedButton(onClick = { dialog = ReportDialog.CHOOSE }, enabled = !state.reportBusy,
        modifier = Modifier.fillMaxWidth()) {
        Text(if (state.reportBusy) "Собираем отчёт…" else "Отправить отчёт")
    }
    val ready = state.reportPreviewMinutes == minutes
    val available = parts.filterTo(mutableSetOf()) { ready && (state.reportCounts[it] ?: 0) > 0 }
    val canShare = available.isNotEmpty() && !state.reportBusy
    fun share() {
        dialog = null
        actions.onShareReport(minutes, available)
    }
    when (dialog) {
        null -> return
        ReportDialog.ENABLE -> {
            var background by rememberSaveable { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { dialog = ReportDialog.CHOOSE },
                title = { Text("Включить запись для отчёта?") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("В течение суток, пока приложение на экране, сохраняем звук разговоров (в том числе с резервного микрофона телефона), текст на телефоне и очках, имена, личные образцы голоса, проверки контактов и калибровку. Звук из медиа на устройстве не записываем.\n\nПредупредите всех и получите их согласие. Записи хранятся на телефоне до 24 часов, не больше 128 МБ. Старые удаляются первыми. Автоматической отправки нет.")
                        ReportCheck("Записывать активный разговор G2 и в фоне", background) { background = it }
                        Text("Необязательно. Для фоновой записи нужно разрешить уведомления.")
                    }
                },
                confirmButton = { TextButton(onClick = {
                    dialog = null
                    if (background) actions.onReportBackground() else actions.onReportRecording(true)
                }) { Text("Все согласны, включить") } },
                dismissButton = { TextButton(onClick = { dialog = ReportDialog.CHOOSE }) { Text("Отмена") } })
        }
        ReportDialog.PARTIAL -> AlertDialog(onDismissRequest = { dialog = ReportDialog.CHOOSE },
            title = { Text("Не все данные доступны") },
            text = {
                val missing = parts.filterNot { it in available }.joinToString("\n") { it.title }
                Text(if (ready) "За выбранное время нет фрагментов:\n$missing\n\nВключить в ZIP только доступные данные?"
                    else "Вернитесь к выбору, чтобы обновить список фрагментов.", Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(enabled = canShare, onClick = { share() }) { Text("Поделиться доступными") } },
            dismissButton = { TextButton(onClick = { dialog = ReportDialog.CHOOSE }) { Text("Назад") } })
        ReportDialog.CLEAR -> AlertDialog(onDismissRequest = { dialog = null },
            title = { Text("Удалить данные отчёта?") },
            text = { Text("Запись выключится. Удалим местные копии отчётов и записи для них. Контакты и история останутся. Уже отправленные файлы останутся у получателей.") },
            confirmButton = { TextButton(onClick = { dialog = null; actions.onClearReport() }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } })
        ReportDialog.CHOOSE -> {
            LaunchedEffect(minutes, state.reportRecording) { actions.onReportPreview(minutes) }
            AlertDialog(onDismissRequest = { dialog = null }, title = { Text("Отчёт о работе") }, text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Запись до события", style = MaterialTheme.typography.titleMedium)
                    Text(when {
                        !state.reportRecording -> "Ошибки сохраняются автоматически. Чтобы сохранить звук, текст и имена, включите запись до разговора, проверки голоса или калибровки."
                        state.reportBackground -> "Запись включена. Активный разговор G2 записывается и в фоне."
                        else -> "Запись включена, пока приложение на экране."
                    })
                    OutlinedButton(onClick = {
                        if (state.reportRecording) actions.onReportRecording(false) else dialog = ReportDialog.ENABLE
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (state.reportRecording) "Остановить запись" else "Включить запись звука") }
                    Text("Что включить в ZIP", style = MaterialTheme.typography.titleMedium)
                    Text("Галочки выбирают уже сохранённые данные за указанный период. Они не включают запись.")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(15 to "15 мин", 60 to "Час", 1440 to "Сутки").forEach { (value, label) ->
                            FilterChip(minutes == value, { minutes = value }, { Text(label) })
                        }
                    }
                    ReportPart.entries.forEach { part ->
                        val count = state.reportCounts[part] ?: 0
                        val status = when {
                            !ready -> "Проверяем…"
                            count > 0 -> "Доступно фрагментов: $count"
                            else -> "Нет записей (0)"
                        }
                        ReportCheck(part.title, part in parts, status) { checked ->
                            parts = ArrayList(if (checked) parts + part else parts - part)
                        }
                    }
                    TextButton(onClick = { parts = ArrayList(ReportPart.entries) }) { Text("Выбрать всё") }
                    if (ready && available.isEmpty()) Text("Выберите хотя бы одну категорию с записями или измените период.")
                    Text("В ZIP попадут только доступные записи. Архив без пароля. Отправляйте только доверенному человеку с согласия участников. Получателя выберете в мессенджере.")
                    TextButton(onClick = { dialog = ReportDialog.CLEAR }) { Text("Удалить данные отчёта") }
                }
            }, confirmButton = {
                Button(enabled = canShare, onClick = {
                    if (available.size == parts.size) share() else dialog = ReportDialog.PARTIAL
                }) { Text("Поделиться ZIP") }
            }, dismissButton = { TextButton(onClick = { dialog = null }) { Text("Закрыть") } })
        }
    }
}

@Composable
private fun ReportCheck(title: String, checked: Boolean, status: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title)
            if (status != null) Text(status, style = MaterialTheme.typography.bodySmall)
        }
    }
}
