package org.localcaptions.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

private enum class ReportDialog { CHOOSE, ENABLE, CLEAR }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReportControls(state: AppUiState, actions: AppActions) {
    var dialog by remember { mutableStateOf<ReportDialog?>(null) }
    OutlinedButton(onClick = { dialog = ReportDialog.CHOOSE }, enabled = !state.reportBusy,
        modifier = Modifier.fillMaxWidth()) {
        Text(if (state.reportBusy) "Собираем отчёт…" else "Отправить отчёт")
    }
    when (dialog) {
        null -> return
        ReportDialog.ENABLE -> AlertDialog(onDismissRequest = { dialog = null },
            title = { Text("Сохранять звук для отчёта?") },
            text = { Text("В течение суток, пока приложение на экране, будут записываться разговоры, образцы и проверки из контактов, калибровка, а также текст и имена с очков. Предупредите всех и получите их согласие.\n\nЗаписи хранятся на телефоне до 24 часов, не больше 128 МБ. Старые записи удаляются первыми. Ничего не отправляется автоматически.", Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { dialog = null; actions.onReportRecording(true) }) { Text("Все согласны, включить") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } })
        ReportDialog.CLEAR -> AlertDialog(onDismissRequest = { dialog = null },
            title = { Text("Удалить данные отчёта?") },
            text = { Text("Запись выключится. Удалим местные копии отчётов и записи для них. Контакты и история останутся. Уже отправленные файлы останутся у получателей.") },
            confirmButton = { TextButton(onClick = { dialog = null; actions.onClearReport() }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } })
        ReportDialog.CHOOSE -> {
            var minutes by remember { mutableIntStateOf(60) }
            var parts by remember { mutableStateOf(setOf(ReportPart.LOG)) }
            AlertDialog(onDismissRequest = { dialog = null }, title = { Text("Отчёт о работе") }, text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (state.reportRecording) "Запись для отчёта включена." else "Ошибки сохраняются автоматически. Для записи звука включите её до разговора или калибровки.")
                    OutlinedButton(onClick = {
                        if (state.reportRecording) actions.onReportRecording(false) else dialog = ReportDialog.ENABLE
                    }, modifier = Modifier.fillMaxWidth()) { Text(if (state.reportRecording) "Остановить запись" else "Включить запись звука") }
                    Text("За какое время", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(15 to "15 мин", 60 to "Час", 1440 to "Сутки").forEach { (value, label) ->
                            FilterChip(minutes == value, { minutes = value }, { Text(label) })
                        }
                    }
                    Text("Что отправить", style = MaterialTheme.typography.titleMedium)
                    ReportPart.entries.forEach { part ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(part in parts, role = Role.Checkbox) {
                            parts = if (it) parts + part else parts - part
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(part in parts, onCheckedChange = null)
                            Text(part.title, Modifier.padding(start = 12.dp))
                        }
                    }
                    TextButton(onClick = { parts = ReportPart.entries.toSet() }) { Text("Выбрать всё") }
                    Text("В ZIP попадут только доступные записи. Архив без пароля. Отправляйте только доверенному человеку с согласия участников. Получателя выберете в мессенджере.")
                    TextButton(onClick = { dialog = ReportDialog.CLEAR }) { Text("Удалить данные отчёта") }
                }
            }, confirmButton = {
                Button(enabled = parts.isNotEmpty() && !state.reportBusy, onClick = {
                    dialog = null; actions.onShareReport(minutes, parts)
                }) { Text("Поделиться ZIP") }
            }, dismissButton = { TextButton(onClick = { dialog = null }) { Text("Закрыть") } })
        }
    }
}
