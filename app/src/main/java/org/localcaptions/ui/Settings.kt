package org.localcaptions.ui

import org.localcaptions.audio.PHONE_MIC
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.localcaptions.core.NpuStatus
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.VoiceModel
import kotlin.math.roundToInt

@Composable
private fun SettingsDetails(title: String, content: @Composable () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().semantics {
        stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто"
    }) {
        Text(title, Modifier.weight(1f))
        Text(if (expanded) "−" else "+", style = MaterialTheme.typography.titleLarge)
    }
    if (expanded) content()
}

@Composable
private fun RetentionChoice(title: String, value: org.localcaptions.core.Retention, choose: (org.localcaptions.core.Retention) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(title + " · " + value.label) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            org.localcaptions.core.Retention.entries.forEach { period ->
                DropdownMenuItem(text = { Text(period.label) }, onClick = { open = false; choose(period) })
            }
        }
    }
}

@Composable
internal fun GlassesSwitch(state: AppUiState, actions: AppActions) {
    Row(Modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Очки Even G2", style = MaterialTheme.typography.titleMedium)
            Text(state.glasses?.label ?: "Выключены")
        }
        Switch(state.g2Enabled, actions.onG2, enabled = !state.busy && !state.devicePlayback && state.enrollment == null,
            modifier = Modifier.semantics { contentDescription = "Очки Even G2" })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceModes(state: AppUiState, actions: AppActions) {
    val selected = state.activeMode.takeIf { state.listening || state.paused } ?: state.preferences.speakerMode
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(SpeakerMode.OWNER to "Только мой", SpeakerMode.LITE to "Знакомые голоса",
            SpeakerMode.FULL to "Все собеседники", SpeakerMode.TEXT_ONLY to "Только текст").forEach { (mode, title) ->
            FilterChip(selected = selected == mode, onClick = { actions.onMode(mode) }, label = { Text(title) },
                enabled = !state.busy && (mode != SpeakerMode.FULL || state.fullModeAvailable) &&
                    !(state.g2Enabled && state.dictation && mode == SpeakerMode.TEXT_ONLY), modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsScreen(state: AppUiState, actions: AppActions, onHistory: () -> Unit) {
    var installConsent by remember { mutableStateOf<UiModel?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Чьи голоса узнавать", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        VoiceModes(state, actions)
        val selected = state.activeMode.takeIf { state.listening || state.paused } ?: state.preferences.speakerMode
        if (selected == SpeakerMode.OWNER) {
            val enrolled = state.contacts.any { it.isSelf && state.profileCounts.getOrDefault(it.id, 0) > 0 }
            Text(when {
                !state.g2Enabled && !enrolled -> "Запишите «Мой голос» в контактах. Пока показываем речь без имён."
                !state.g2Enabled && !state.preferences.automaticRecognition -> "Включите «Узнавать знакомых по голосу», чтобы распознать свой голос."
                state.g2Enabled && (!enrolled || !state.preferences.automaticRecognition) -> "Метка «Я» по сигналу очков. Голоса собеседников не определяются."
                else -> "Только у ваших реплик будет метка «Я». Голоса собеседников не определяются."
            })
        }
        HorizontalDivider()
        GlassesSwitch(state, actions)
        state.glasses?.let { GlassesHint(it) }
        state.fallbackStatus?.let { Text(it) }
        Text(G2_NOTICE,
            style = MaterialTheme.typography.bodyMedium)
        val defaultOwnerId = state.contacts.firstOrNull { it.isSelf }?.id
        val selectedWearerId = state.preferences.wearerContactId ?: defaultOwnerId
        val selectedWearer = state.contacts.firstOrNull { it.id == selectedWearerId }
        val calibrated = state.preferences.wearerProfileId != null && state.preferences.wearerRmsDb != null && selectedWearerId != null && (state.profileCounts[selectedWearerId] ?: 0) > 0
        if (state.g2Enabled) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Владелец очков и калибровка", style = MaterialTheme.typography.titleMedium)
            if (state.contacts.size > 1 || state.contacts.any { !it.isSelf }) {
                var chooseWearer by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton(onClick = { chooseWearer = true }, enabled = !state.busy && state.enrollment == null) {
                        Text("Очки носит: ${selectedWearer?.name ?: "Я"}")
                    }
                    DropdownMenu(expanded = chooseWearer, onDismissRequest = { chooseWearer = false }) {
                        state.contacts.forEach { contact ->
                            DropdownMenuItem(text = { Text(if (contact.isSelf) "${contact.name} (Я)" else contact.name) },
                                onClick = { chooseWearer = false; actions.onWearerContact(contact.id) })
                        }
                    }
                }
            }
            Text(
                if (calibrated) "Калибровка с очков готова (${selectedWearer?.name ?: "Я"}). В разговоре видна вся речь."
                else "Наденьте очки. Записывайте голос для «${selectedWearer?.name ?: "Я"}» только с согласия владельца.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("Прочитайте вслух текст на экране. Запись займёт 6 секунд.")
            val canCalibrate = !state.busy && state.enrollment == null
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.onCalibrateWearer, enabled = canCalibrate) {
                    Text(if (calibrated) "Перекалибровать" else "Калибровать голос")
                }
                if (calibrated) {
                    OutlinedButton(onClick = actions.onClearWearerCalibration, enabled = !state.busy && state.enrollment == null) {
                        Text("Сбросить")
                    }
                }
            }
        }
        HorizontalDivider()
        Text("История разговоров", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        ToggleRow("Сохранять разговоры", state.preferences.saveSummaries, actions.onSaveSummaries,
            "В истории останутся текст и образцы голосов. Звук для отчёта сохраняется отдельно, только по вашему выбору.")
        OutlinedButton(onClick = onHistory, modifier = Modifier.fillMaxWidth()) { Text("Открыть историю") }
        HorizontalDivider()
        ReportControls(state, actions)
        var showNews by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { showNews = true }, modifier = Modifier.fillMaxWidth()) {
            Text("Что нового · " + org.localcaptions.BuildConfig.VERSION_NAME)
        }
        if (showNews) WhatsNew { showNews = false }
        UpdateSettings(state)
        SettingsDetails("Дополнительные настройки") {
            when (state.npu.status) {
                NpuStatus.UNSUPPORTED -> Text("Нейропроцессор не поддерживается")
                NpuStatus.READY -> Text("Нейропроцессор готов")
                NpuStatus.PREPARING -> {
                    Text("Подготовка нейропроцессора: ${state.npu.elapsedSeconds} с")
                    OutlinedButton(onClick = actions.onCancelNpu) { Text("Отменить подготовку") }
                }
                else -> {
                    if (state.npu.status == NpuStatus.ERROR) Text("Не удалось подготовить нейропроцессор")
                    if (state.listening || state.paused) Text("Чтобы начать подготовку, завершите разговор.")
                    Button(onClick = actions.onPrepareNpu, enabled = !state.listening && !state.paused && !state.busy && state.enrollment == null) { Text("Подготовить нейропроцессор") }
                }
            }
            if (state.g2Enabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!state.dictation, { actions.onDictation(false) }, { Text("Разговор") })
                    FilterChip(state.dictation, { actions.onDictation(true) }, { Text("Диктовка") },
                        enabled = !state.listening || state.activeMode != SpeakerMode.TEXT_ONLY)
                }
                if (state.dictation) Text("Только ваша речь. Сначала запишите образец «Мой голос».")
            }
            HorizontalDivider()
            if (!state.g2Enabled && selected != SpeakerMode.OWNER) ToggleRow("Все собеседники на мощных телефонах", state.preferences.autoFull, actions.onAutoFull,
                "При новом разговоре включать этот режим, если он уже работал в реальном времени без переключения на экономный режим")
            RetentionChoice("Хранить текст", state.preferences.textRetention, actions.onTextRetention)
            RetentionChoice("Хранить временные голоса", state.preferences.voiceRetention, actions.onVoiceRetention)
            Text("При заполнении 500 МБ сначала удаляются самые старые разговоры.")
            Text("Выбор моделей", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Распознавание голосов в очках", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VoiceModel.entries.forEach { model ->
                        FilterChip(selected = model == state.preferences.g2VoiceModel,
                            onClick = { actions.onG2VoiceModel(model) }, label = { Text(model.label) },
                            enabled = state.canChooseG2VoiceModel && state.models.any { it.id == model.id && it.installed })
                    }
                }
                Text(when {
                    state.listening || state.paused -> "Чтобы сменить модель, завершите разговор."
                    state.enrollment != null -> "Сначала завершите запись или проверку голоса."
                    else -> "У каждой модели свои образцы и калибровка. Микрофон телефона всегда использует CAM++."
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val asrModels = state.models.filter { it.selectableAsr }
            if (asrModels.isNotEmpty()) {
                Text("Распознавание текста", style = MaterialTheme.typography.titleMedium)
                Text("Модель распознавания меняется перед новым разговором. Режим определения голосов можно менять во время разговора.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                asrModels.forEach { model ->
                    val canSelect = model.installed && !state.busy && !state.listening && !state.paused
                    Row(Modifier.fillMaxWidth().clickable(enabled = canSelect) { actions.onAsrModel(model.id) },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RadioButton(selected = state.preferences.asrModel == model.id, onClick = { actions.onAsrModel(model.id) },
                            enabled = canSelect, modifier = Modifier.semantics { contentDescription = model.name })
                        Column(Modifier.weight(1f)) {
                            Text(model.name)
                            if (!model.installed) Text("Сначала установите модель", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            SettingsDetails("Модели на телефоне") {
                Text("Модели входят в приложение и работают без интернета.")
                if (state.models.isEmpty()) Text("Каталог моделей недоступен. Перезапустите приложение или проверьте установку.")
                state.models.forEach { model ->
                    Card {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(model.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Text(model.purpose, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Text(model.detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(when {
                                model.downloading -> "Загрузка и проверка целостности…"
                                model.installed -> "Установлена · доступна офлайн"
                                model.downloadable -> "Не установлена"
                                else -> "Недоступна в этой сборке"
                            }, style = MaterialTheme.typography.labelLarge)
                            if (model.downloading) {
                                model.progress?.let { progress ->
                                    LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                                    Text("${(progress.coerceIn(0f, 1f) * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                                } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                OutlinedButton(onClick = { actions.onCancelInstall(model.id) }, modifier = Modifier.fillMaxWidth()) { Text("Отменить загрузку") }
                            } else if (!model.installed && model.downloadable) {
                                Button(onClick = { installConsent = model }, modifier = Modifier.fillMaxWidth()) { Text("Загрузить модель") }
                            }
                        }
                    }
                }
            }
            Text("Диагностика", style = MaterialTheme.typography.titleMedium)
            Text(state.diagnosticSummary, style = MaterialTheme.typography.bodyMedium)
            Text("Контакты и история хранятся на телефоне в зашифрованном виде. В отчёт можно отдельно включить звук и субтитры.")
        }
        Spacer(Modifier.height(12.dp))
    }
    installConsent?.let { model ->
        AlertDialog(onDismissRequest = { installConsent = null }, title = { Text("Загрузить ${model.name}?") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(model.detail)
                Text("Понадобятся интернет и свободное место на телефоне. Дождитесь окончания загрузки и проверки целостности. Речь и контакты не передаются.")
            } },
            confirmButton = { TextButton(onClick = { installConsent = null; actions.onInstallModel(model.id) }) { Text("Загрузить") } },
            dismissButton = { TextButton(onClick = { installConsent = null }) { Text("Отмена") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MicrophoneSheet(state: AppUiState, actions: AppActions, onClose: () -> Unit) {
    var confirmation by remember { mutableStateOf<UiAudioInput?>(null) }
    fun select(input: UiAudioInput) {
        if (input.bluetooth && !state.preferences.bluetoothInputAccepted) confirmation = input
        else { actions.onInput(input.id); onClose() }
    }
    ModalBottomSheet(onDismissRequest = onClose, contentWindowInsets = { WindowInsets.safeDrawing }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Микрофон для субтитров", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Фактически: ${state.actualInput}", style = MaterialTheme.typography.titleMedium)
            Text("Для разговора рядом оставьте «Микрофон телефона». Если хотите говорить через гарнитуру, выберите её в списке.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.inputs.isEmpty()) Text("Доступных входов пока нет. Дайте разрешение на микрофон при начале разговора и обновите список.")
            val phone = state.inputs.filter { it.name == PHONE_MIC }
            val preferPhone = state.preferences.preferBuiltInInput || phone.any { it.id == state.preferences.preferredInputId }
            state.inputs.forEach { input ->
                if (input.name == PHONE_MIC && input !== phone.first()) return@forEach
                Row(Modifier.fillMaxWidth().clickable(enabled = input.available) { select(input) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RadioButton(selected = if (preferPhone) input.name == PHONE_MIC else state.preferences.preferredInputId == input.id,
                        onClick = { select(input) }, enabled = input.available,
                        modifier = Modifier.semantics { contentDescription = input.name })
                    Column(Modifier.weight(1f)) {
                        Text(input.name, style = MaterialTheme.typography.titleMedium)
                        if (input.detail.isNotBlank()) Text(input.detail, style = MaterialTheme.typography.bodyMedium)
                        if (!input.available) Text("Вход сейчас недоступен", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            OutlinedButton(onClick = actions.onRefreshInputs, modifier = Modifier.fillMaxWidth()) { Text("Обновить список входов") }
            TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Готово") }
        }
        confirmation?.let { input ->
            AlertDialog(
                onDismissRequest = { confirmation = null },
                title = { Text("Использовать Bluetooth-микрофон?") },
                text = { Text("Гарнитура переключится в режим звонка (hands-free). Пока работают субтитры, звук в наушниках станет хуже, а слуховые аппараты могут перестать получать звук телефона. Микрофон может передавать речь в узкой полосе (8–16 кГц), поэтому распознавание может быть хуже, чем с микрофоном телефона.") },
                confirmButton = { TextButton(onClick = {
                    confirmation = null; actions.onInput(input.id); onClose()
                }) { Text("Использовать") } },
                dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Отмена") } },
            )
        }
    }
}
