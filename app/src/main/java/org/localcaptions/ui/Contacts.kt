package org.localcaptions.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.enrollmentPhrases

@Composable
internal fun ContactsScreen(state: AppUiState, onAdd: () -> Unit, onEdit: (Contact) -> Unit, onEnroll: (Contact) -> Unit, onProbe: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Голосовые контакты", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Имена и голоса остаются на этом телефоне. Доступ к системным контактам не нужен.",
                modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onAdd, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("+ Добавить контакт") }
            OutlinedTextField(query, { query = it }, label = { Text("Поиск по имени") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        if (state.contacts.isEmpty()) item {
            Card {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Начните с близкого человека", style = MaterialTheme.typography.titleLarge)
                    Text("Сохраните имя, затем с согласия собеседника предложите ему прочитать шесть коротких фраз. Контакт без образца доступен для ручного назначения имени.")
                    Text("Для собственного голоса включите отметку «Мой голос»: его речь можно будет скрывать.")
                }
            }
        }
        val filtered = state.contacts.filter { it.name.contains(query, ignoreCase = true) }
        if (state.contacts.isNotEmpty() && filtered.isEmpty()) item { Text("По этому имени никого нет") }
        items(filtered, key = { it.id }) { contact ->
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(16.dp).background(Color(contact.color), CircleShape))
                        Text(contact.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    }
                    Text(if (contact.type == ContactType.EXCLUDED) "Не показывать речь" else "Показывать речь",
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    if (contact.isSelf) Text("Мой голос", style = MaterialTheme.typography.labelLarge)
                    contact.note?.takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    val samples = state.profileCounts[contact.id] ?: 0
                    Text(if (samples > 0) "Голосовых образцов: $samples" else "Без голосового профиля · только ручная привязка",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onEdit(contact) }, modifier = Modifier.weight(1f)) { Text("Изменить") }
                        Button(onClick = { onEnroll(contact) }, modifier = Modifier.weight(1f), enabled = !state.busy) {
                            Text("Записать голос")
                        }
                    }
                    if (samples > 0) TextButton(onClick = { onProbe(contact.id) },
                        enabled = !state.listening && !state.paused && !state.busy) { Text("Проверить новой фразой") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ContactEditor(
    contact: Contact?, onClose: () -> Unit, onSave: (Contact) -> Unit, onDelete: (String) -> Unit,
    onClearProfiles: (String) -> Unit, onEnroll: ((Contact) -> Unit)?, profileCount: Int,
) {
    var name by rememberSaveable(contact?.id) { mutableStateOf(contact?.name.orEmpty()) }
    var note by rememberSaveable(contact?.id) { mutableStateOf(contact?.note.orEmpty()) }
    var color by rememberSaveable(contact?.id) { mutableLongStateOf(contact?.color ?: 0xFF405774) }
    var excluded by rememberSaveable(contact?.id) { mutableStateOf(contact?.type == ContactType.EXCLUDED) }
    var own by rememberSaveable(contact?.id) { mutableStateOf(contact?.isSelf == true) }
    var deleteConfirm by remember { mutableStateOf(false) }
    val draft = {
        (contact ?: Contact(name = name.trim())).copy(name = name.trim(), note = note.trim().ifEmpty { null },
            color = color, type = if (excluded) ContactType.EXCLUDED else ContactType.NORMAL, isSelf = own,
            updatedAt = System.currentTimeMillis())
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("Закрыть") }
                    Text(if (contact == null) "Новый контакт" else "Контакт", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Как подписывать речь", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    OutlinedTextField(name, { name = it.take(120) }, label = { Text("Имя или обозначение") }, singleLine = true,
                        supportingText = { Text("${name.length}/120") },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(note, { note = it.take(2000) }, label = { Text("Заметка · необязательно") },
                        supportingText = { Text("${note.length}/2000") },
                        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4)
                    Text("Цвет метки", style = MaterialTheme.typography.titleMedium)
                    val colors = listOf(0xFF405774, 0xFF704D39)
                    val labels = listOf("Серо-синий", "Коричневый")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        colors.forEachIndexed { index, value ->
                            Box(Modifier.size(52.dp).border(if (color == value) 3.dp else 1.dp,
                                if (color == value) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant, CircleShape)
                                .clickable { color = value }.semantics {
                                    contentDescription = labels[index]
                                    selected = color == value
                                    role = Role.RadioButton
                                }, contentAlignment = Alignment.Center) {
                                Box(Modifier.size(34.dp).background(Color(value), CircleShape))
                            }
                        }
                    }
                    ToggleRow("Мой голос", own, { own = it; if (it) excluded = true }, "При включении по умолчанию скрываем вашу речь")
                    ToggleRow("Не показывать речь", excluded, { excluded = it }, "Скрывать только надёжно определённые реплики этого человека")
                    HorizontalDivider()
                    Text("Голосовой профиль", style = MaterialTheme.typography.titleLarge)
                    Text(if (profileCount > 0) "Голосовых образцов: $profileCount" else "Образцов пока нет. Имя можно назначить вручную во время разговора.")
                    if (profileCount > 0 && contact != null) TextButton(onClick = { onClearProfiles(contact.id) }) { Text("Удалить все голосовые образцы") }
                    if (onEnroll != null && contact != null) OutlinedButton(onClick = { onSave(draft()); onEnroll(draft()) },
                        modifier = Modifier.fillMaxWidth(), enabled = name.isNotBlank()) { Text("Добавить голосовые образцы") }
                    Text("Голосовые векторы сохраняются локально с согласия собеседника. Удаление контакта удалит и его образцы.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (contact != null) TextButton(onClick = { deleteConfirm = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Удалить контакт и голос") }
                    Spacer(Modifier.height(16.dp))
                }
                Button(onClick = { onSave(draft()) }, enabled = name.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 56.dp)) { Text("Сохранить контакт") }
            }
        }
    }
    if (deleteConfirm && contact != null) AlertDialog(onDismissRequest = { deleteConfirm = false },
        title = { Text("Удалить ${contact.name}?") },
        text = { Text("Контакт и все его голосовые образцы будут удалены. Имя в текущем разговоре будет снято.") },
        confirmButton = { TextButton(onClick = { onDelete(contact.id) }) { Text("Удалить", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleteConfirm = false }) { Text("Отмена") } })
}

@Composable
internal fun ConsentDialog(contact: Contact, ready: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var consent by rememberSaveable { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Записать голос: ${contact.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Передайте телефон собеседнику. На экране появятся шесть коротких фраз. Пусть читает только он. Идущий разговор будет на паузе.")
                Text("Голосовой профиль — чувствительные данные. Он останется на телефоне. Сырой звук после обработки не сохраняется.")
                Row(Modifier.fillMaxWidth().clickable { consent = !consent }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(consent, { consent = it })
                    Text("Собеседник согласен на создание и хранение голосового профиля", Modifier.weight(1f))
                }
            }
        }, confirmButton = { TextButton(onClick = onConfirm, enabled = consent && ready) { Text("Начать запись") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}

@Composable
internal fun EnrollmentDialog(enrollment: UiEnrollment, contact: Contact?, actions: AppActions) {
    Dialog(onDismissRequest = actions.onCancelEnrollment, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Text(contact?.name ?: "Контакт", style = MaterialTheme.typography.titleLarge)
                if (enrollment.isProbe) {
                    Text("Проверка голоса новой фразой", style = MaterialTheme.typography.headlineMedium)
                    Text("${enrollment.elapsedSeconds} из 6 секунд")
                    Text("Скажите новую фразу, которой не было в образце. Эта проверка не изменяет голосовой профиль.")
                    if (enrollment.recording) Button(onClick = actions.onStopEnrollment) { Text("Остановить запись") }
                } else if (enrollment.recording) {
                    Text("Фраза ${enrollment.phraseIndex + 1} из ${enrollmentPhrases.size}")
                    Text(enrollmentPhrases[enrollment.phraseIndex], style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (enrollment.recording && !enrollment.retry) SignalMeter(enrollment.signalLevel)
                Text(enrollment.qualityMessage, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (enrollment.retry) Button(onClick = actions.onRetryPhrase) { Text("Ещё раз") }
                if (!enrollment.isProbe && !enrollment.busy && !enrollment.recording && !enrollment.saved && contact != null)
                    Button(onClick = { actions.onStartEnrollment(contact.id) }) { Text("Записать заново") }
                TextButton(onClick = actions.onCancelEnrollment, modifier = Modifier.fillMaxWidth()) {
                    Text(if (enrollment.saved || enrollment.isProbe) "Готово" else "Закрыть")
                }
            }
        }
    }
}

