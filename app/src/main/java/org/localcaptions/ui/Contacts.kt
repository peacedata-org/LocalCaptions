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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextDecoration
import org.localcaptions.core.deliveryHint
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.localcaptions.core.contactHues
import org.localcaptions.core.nextContactHue
import org.localcaptions.core.existingContact
import org.localcaptions.core.Contact
import org.localcaptions.core.ContactType
import org.localcaptions.core.enrollmentPhrases

@Composable
internal fun ContactsScreen(state: AppUiState, onAdd: () -> Unit, onOwner: () -> Unit, onEdit: (Contact) -> Unit, onEnroll: (Contact) -> Unit, onProbe: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Голосовые контакты", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (state.g2Enabled) Text("Запись и проверка идут с очков. На это время субтитры приостановятся.")
            Text("Имена и голоса остаются на этом телефоне. Доступ к системным контактам не нужен.",
                modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onOwner, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Мой голос") }
            Text("Запишите свой голос, чтобы приложение отличало вас от собеседников.", modifier = Modifier.padding(vertical = 8.dp))
            OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("+ Добавить контакт") }
            OutlinedTextField(query, { query = it }, label = { Text("Поиск по имени") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        if (state.contacts.isEmpty()) item {
            Card {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Начните с близкого человека", style = MaterialTheme.typography.titleLarge)
                    Text("Попросите человека прочитать несколько фраз — так приложение запомнит его голос. Можно сохранить только имя.")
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
                    Text(if (contact.type == ContactType.EXCLUDED) "Речь приглушена" else "Обычная речь",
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
                        enabled = (state.g2Enabled || (!state.listening && !state.paused)) && !state.busy) { Text("Проверить новой фразой") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ContactEditor(
    contact: Contact?, contacts: List<Contact>, onClose: () -> Unit, onSave: (Contact) -> Unit, onDelete: (String) -> Unit,
    onClearProfiles: (String) -> Unit, onEnroll: (Contact) -> Unit, profileCount: Int,
) {
    var name by rememberSaveable(contact?.id) { mutableStateOf(contact?.name.orEmpty()) }
    var note by rememberSaveable(contact?.id) { mutableStateOf(contact?.note.orEmpty()) }
    var color by rememberSaveable(contact?.id) { mutableLongStateOf(contact?.color ?: nextContactHue(contacts)) }
    var excluded by rememberSaveable(contact?.id) { mutableStateOf(contact?.type == ContactType.EXCLUDED) }
    val own = contact?.isSelf == true
    val duplicate = if (name.isBlank()) null else existingContact(contacts, Contact(id = contact?.id ?: "draft", name = name))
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
                    if (duplicate != null) {
                        Text("Такой контакт уже есть. Можно дополнить его голосовую запись.")
                        TextButton(onClick = { onEnroll(duplicate) }) { Text("Добавить голос к контакту «${duplicate.name}»") }
                    }
                    OutlinedTextField(note, { note = it.take(2000) }, label = { Text("Заметка · необязательно") },
                        supportingText = { Text("${note.length}/2000") },
                        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4)
                    Text("Цвет метки", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        contactHues.forEach { (value, label) ->
                            Box(Modifier.size(52.dp).border(if (color == value) 3.dp else 1.dp,
                                if (color == value) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant, CircleShape)
                                .clickable { color = value }.semantics {
                                    contentDescription = label
                                    selected = color == value
                                    role = Role.RadioButton
                                }, contentAlignment = Alignment.Center) {
                                Box(Modifier.size(34.dp).background(Color(value), CircleShape))
                            }
                        }
                    }
                    if (own) Text("Мой голос · ваши реплики подписаны «Я»")
                    ToggleRow("Приглушать", excluded, { excluded = it }, "Реплики останутся в ленте, но будут мельче и серым цветом")
                    HorizontalDivider()
                    Text("Голосовой профиль", style = MaterialTheme.typography.titleLarge)
                    Text(if (profileCount > 0) "Голосовых образцов: $profileCount" else "Образцов пока нет. Имя можно назначить вручную во время разговора.")
                    if (profileCount > 0 && contact != null) TextButton(onClick = { onClearProfiles(contact.id) }) { Text("Удалить все голосовые образцы") }
                    Text("Голос хранится только на телефоне. Если удалить контакт, его голос тоже удалится.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (contact != null) TextButton(onClick = { deleteConfirm = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Удалить контакт и голос") }
                    Spacer(Modifier.height(16.dp))
                }
                Button(onClick = { onEnroll(draft()) }, enabled = name.isNotBlank() && duplicate == null,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 56.dp)) { Text("Записать голос") }
                OutlinedButton(onClick = { onSave(draft()) }, enabled = name.isNotBlank() && duplicate == null,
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



internal const val CALIBRATION_PHRASE = "Сегодня хорошая погода. После обеда я пойду гулять в парк и встречусь с друзьями."

@Composable
internal fun EnrollmentDialog(enrollment: UiEnrollment, contact: Contact?, actions: AppActions) {
    Dialog(onDismissRequest = actions.onCancelEnrollment, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (!enrollment.calibrating) Text(contact?.name ?: "Контакт", style = MaterialTheme.typography.titleLarge)
                if (enrollment.calibrating) {
                    Text("Калибровка с очков", style = MaterialTheme.typography.headlineMedium)
                    if (enrollment.recording) {
                        Text("Читайте вслух обычным голосом:", style = MaterialTheme.typography.titleLarge)
                        Text(CALIBRATION_PHRASE, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text("${enrollment.elapsedSeconds} из 6 секунд · говорит только владелец")
                    }
                } else if (enrollment.isProbe) {
                    Text("Проверка голоса новой фразой", style = MaterialTheme.typography.headlineMedium)
                    Text("${enrollment.elapsedSeconds} из 6 секунд")
                    Text("Скажите новую фразу, которой не было в образце. Эта проверка не изменяет голосовой профиль.")
                    if (enrollment.recording) Button(onClick = actions.onStopEnrollment) { Text("Остановить запись") }
                } else if (enrollment.recording) {
                    Text("Фраза ${enrollment.phraseIndex + 1} из ${enrollmentPhrases.size}")
                    deliveryHint(enrollment.phraseIndex)?.let { hint ->
                        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.large) {
                            Text("Как сказать: $hint", Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                    val done = MaterialTheme.colorScheme.onSurfaceVariant
                    Text(buildAnnotatedString {
                        enrollmentPhrases[enrollment.phraseIndex].split(' ').forEachIndexed { index, word ->
                            if (index > 0) append(' ')
                            if (index in enrollment.matched) withStyle(SpanStyle(color = done, textDecoration = TextDecoration.Underline)) { append(word) }
                            else append(word)
                        }
                    }, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    Text("Чистой речи: ${enrollment.usableSeconds} с · минимум 20 с")
                }
                if (enrollment.recording && !enrollment.retry && !enrollment.busy) {
                    SignalMeter(enrollment.signalLevel)
                    if (!enrollment.isProbe) Text("Уровень: ${(-60 + 48 * enrollment.signalLevel).toInt()} дБFS · шкала от −60 до −12", style = MaterialTheme.typography.labelSmall)
                }
                if (!enrollment.isProbe && enrollment.recording && !enrollment.busy && enrollment.usableSeconds >= 20)
                    Button(onClick = actions.onFinishEnrollment) { Text("Хватит, сохранить") }
                Text(enrollment.qualityMessage, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (enrollment.retry) Button(onClick = actions.onRetryPhrase) { Text("Ещё раз") }
                if (!enrollment.isProbe && !enrollment.busy && !enrollment.recording && !enrollment.saved && contact != null)
                    Button(onClick = { actions.onStartEnrollment(contact.id) }) { Text("Записать заново") }
                TextButton(onClick = actions.onCancelEnrollment, modifier = Modifier.fillMaxWidth()) {
                    Text(if (enrollment.recording) "Отмена" else if (enrollment.saved || enrollment.isProbe) "Готово" else "Закрыть")
                }
            }
        }
    }
}

