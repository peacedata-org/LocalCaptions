package org.localcaptions.ui

import org.localcaptions.core.AppPreferences
import org.localcaptions.core.enrollmentPhrases
import org.localcaptions.core.VoiceModel
import org.localcaptions.core.Contact
import org.localcaptions.core.Retention
import org.localcaptions.core.SummaryUtterance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.localcaptions.core.ConversationSummary
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode

data class UiCaption(
    val id: String,
    val speakerId: String? = null,
    val speakerName: String = "",
    val text: String,
    val isFinal: Boolean = true,
    val overlap: Boolean = false,
    val uncertain: Boolean = false,
    val timeLabel: String = "",
    val contactId: String? = null,
    val startMs: Long = 0,
    val endMs: Long = 0,
    val isSelf: Boolean = false,
)

data class UiAudioInput(
    val id: Int?,
    val name: String,
    val detail: String = "",
    val available: Boolean = true,
    val bluetooth: Boolean = false,
)

data class UiModel(
    val id: String,
    val name: String,
    val purpose: String,
    val detail: String,
    val installed: Boolean = false,
    val downloadable: Boolean = false,
    val downloading: Boolean = false,
    val progress: Float? = null,
    val selectableAsr: Boolean = false,
)

internal fun AppActions.recordOwner(state: AppUiState) {
    val owner = state.contacts.firstOrNull { it.isSelf }
    if (owner == null) onSaveAndEnroll(org.localcaptions.core.Contact.self()) else onStartEnrollment(owner.id)
}

private val calibrationPrompt = enrollmentPhrases.take(2).joinToString(" ")
internal val UiEnrollment.readingPrompt: String
    get() = if (calibrating) calibrationPrompt else enrollmentPhrases[phraseIndex]

data class UiEnrollment(
    val contactId: String,
    val recording: Boolean = false,
    val elapsedSeconds: Int = 0,
    val usableSeconds: Int = 0,
    val signalLevel: Float = 0f,
    val qualityMessage: String = "Прочитайте фразу обычным голосом.",
    val canSave: Boolean = false,
    val busy: Boolean = false,
    val isProbe: Boolean = false,
    val calibrating: Boolean = false,
    val phraseIndex: Int = 0,
    val matched: Set<Int> = emptySet(),
    val retry: Boolean = false,
    val saved: Boolean = false,
)

data class AppUiState(
    val g2Enabled: Boolean = false,
    val g2Audio: Boolean = false,
    val phoneFallback: Boolean = false,
    val devicePlayback: Boolean = false,
    val sound: String? = null,
    val g2Stopped: Boolean = false,
    val glasses: GlassesStatus? = null,
    val dictation: Boolean = false,
    val preferencesLoaded: Boolean = false,
    val loading: org.localcaptions.audio.LoadStage? = null,
    val npu: org.localcaptions.core.NpuPreparation = org.localcaptions.core.NpuPreparation(org.localcaptions.core.NpuStatus.UNSUPPORTED),
    val preferences: AppPreferences = AppPreferences(),
    val listening: Boolean = false,
    val continuePhone: Boolean = false,
    val phoneBackground: Boolean = false,
    val busy: Boolean = false,
    val status: String = "Готово к разговору",
    val error: String? = null,
    val captions: List<UiCaption> = emptyList(),
    val contactsLoading: Boolean = false,
    val contacts: List<Contact> = emptyList(),
    val profileCounts: Map<String, Int> = emptyMap(),
    val inputs: List<UiAudioInput> = emptyList(),
    val actualInput: String = "Маршрут определится после начала записи",
    val models: List<UiModel> = emptyList(),
    val enrollment: UiEnrollment? = null,
    val canUndoBinding: Boolean = false,
    val fullModeAvailable: Boolean = false,
    val liteModeAvailable: Boolean = false,
    val signalLevel: Float = 0f,
    val reportRecording: Boolean = false,
    val reportBusy: Boolean = false,
    val reportBackground: Boolean = false,
    val reportPreviewMinutes: Int = 0,
    val reportCounts: Map<org.localcaptions.data.ReportPart, Int> = emptyMap(),
    val diagnosticSummary: String = "Технические метрики появятся во время разговора",
    val paused: Boolean = false,
    val summaries: List<ConversationSummary> = emptyList(),
    val savingSummary: Boolean = false,
    val mutedVoices: Set<String> = emptySet(),
    val startedAt: Long? = null,
    val activeMode: SpeakerMode? = null,
    val conversation: Int = 0,
)

/** Drops a finished conversation. The new number tells the reader to forget what it picked from the old one. */
internal fun AppUiState.clearConversation() = copy(captions = emptyList(), mutedVoices = emptySet(), conversation = conversation + 1)

internal const val G2_NOTICE = "Очки заменят микрофон телефона. Если во время разговора пропадёт связь с очками, автоматически включится микрофон телефона. Пока очки включены, другие приложения на телефоне могут получить субтитры и имена без пароля."

internal val AppUiState.g2NotificationInput: String
    get() = when {
        g2Stopped -> "Разговор завершён"
        paused -> "Разговор на паузе"
        !listening || devicePlayback -> "Ожидание звука с очков"
        phoneFallback -> "Микрофон телефона · резервный"
        g2Audio -> "Микрофон очков Even G2"
        else -> "Ожидание звука с очков"
    }

internal val AppUiState.fallbackStatus: String?
    get() = if (phoneFallback) "Включён резервный микрофон телефона" else null

internal val AppUiState.canChooseG2VoiceModel: Boolean
    get() = preferencesLoaded && !busy && !listening && !paused && enrollment == null

/** All persistent changes and audio work belong to the host, never to composables. */
data class AppActions(
    val g2FrameAgeMs: () -> Long? = { null },
    val onG2: (Boolean) -> Unit = {},
    val onDevicePlayback: () -> Unit = {},
    val onG2VoiceModel: (VoiceModel) -> Unit = {},
    val onDictation: (Boolean) -> Unit = {},
    val onFinishOnboarding: () -> Unit = {},
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onMode: (SpeakerMode) -> Unit = {},
    val onAutoFull: (Boolean) -> Unit = {},
    val onTextSize: (Int) -> Unit = {},
    val onTheme: (ThemeMode) -> Unit = {},
    val onMuteVoice: (String) -> Unit = {},
    val onAutomaticRecognition: (Boolean) -> Unit = {},
    val onPrepareNpu: () -> Unit = {},
    val onCancelNpu: () -> Unit = {},
    val onKeepScreenOn: (Boolean) -> Unit = {},
    val onInput: (Int?) -> Unit = {},
    val onRefreshInputs: () -> Unit = {},
    val onAsrModel: (String) -> Unit = {},
    val onSaveAndEnroll: (Contact) -> Unit = {},
    val onSaveContact: (Contact) -> Unit = {},
    val onCreateSpeakerContact: (String, Contact, Boolean) -> Unit = { _, _, _ -> },
    val onClearProfiles: (String) -> Unit = {},
    val onDeleteContact: (String) -> Unit = {},
    val onStartEnrollment: (String) -> Unit = {},
    val onStopEnrollment: () -> Unit = {},
    val onFinishEnrollment: () -> Unit = {},
    val onRetryPhrase: () -> Unit = {},
    val onCancelEnrollment: () -> Unit = {},
    val onTestVoice: (String) -> Unit = {},
    val onWearerContact: (String?) -> Unit = {},
    val onCalibrateWearer: () -> Unit = {},
    val onClearWearerCalibration: () -> Unit = {},
    val onBindSpeaker: (String, String?) -> Unit = { _, _ -> },
    val onRememberSpeaker: (String, String) -> Unit = { _, _ -> },
    val onUndoBinding: () -> Unit = {},
    val onInstallModel: (String) -> Unit = {},
    val onCancelInstall: (String) -> Unit = {},
    val onReportRecording: (Boolean) -> Unit = {},
    val onReportPreview: (Int) -> Unit = {},
    val onReportBackground: () -> Unit = {},
    val onClearReport: () -> Unit = {},
    val onShareReport: (Int, Set<org.localcaptions.data.ReportPart>) -> Unit = { _, _ -> },
    val onDismissError: () -> Unit = {},
    val onPause: () -> Unit = {},
    val onPhoneBackground: () -> Unit = {},
    val onTextRetention: (Retention) -> Unit = {},
    val onVoiceRetention: (Retention) -> Unit = {},
    val transcript: (String) -> Flow<List<SummaryUtterance>> = { flowOf(emptyList()) },
    val onHistoryBind: (String, String, Contact, Boolean) -> Unit = { _, _, _, _ -> },
    val onSaveSummaries: (Boolean) -> Unit = {},
    val onDeleteSummary: (String) -> Unit = {},
    val onDeleteAllSummaries: () -> Unit = {},
)
