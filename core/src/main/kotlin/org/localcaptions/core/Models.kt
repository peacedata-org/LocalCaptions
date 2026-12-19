package org.localcaptions.core

import java.util.UUID
import kotlin.math.sqrt

enum class SpeakerMode { LITE, FULL, TEXT_ONLY, OWNER }
enum class VoiceModel(val id: String, val label: String, val version: String) {
    CAM("campplus", "CAM++", "zh-en-16k-advanced-2023"),
    B3("redimnet2-b3", "ReDimNet2-B3", "vox2-lm-16k-onnx"),
}
enum class ContactType { NORMAL, EXCLUDED }
enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class BindingSource { MANUAL, AUTOMATIC }
enum class BindingStatus { TENTATIVE, CONFIRMED }

data class Contact(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val color: Long = contactHues.keys.elementAt(Math.floorMod(id.hashCode(), contactHues.size)),
    val note: String? = null,
    val type: ContactType = ContactType.NORMAL,
    val isSelf: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
) {
    init { require(id.isNotBlank()); require(name.isNotBlank()); require(name.length <= 120); require((note?.length ?: 0) <= 2000) }
    override fun toString() = "Contact(redacted)"
    companion object {
        fun self(name: String = "Мой голос") = Contact(id = "owner", name = name, color = 0xFF327F82, isSelf = true)
    }
}

data class ProfileQuality(
    val cleanSpeechMs: Long,
    val clippingFraction: Float = 0f,
    val overlap: Boolean = false,
    val accepted: Boolean = true,
) {
    val usable: Boolean get() = accepted && cleanSpeechMs >= 1000 &&
        clippingFraction.isFinite() && clippingFraction in 0f..0.01f && !overlap
}

/** Embeddings belong to one exact model version. Never print this sensitive value. */
class VoiceProfile(
    val id: String = UUID.randomUUID().toString(),
    val contactId: String,
    val modelId: String,
    val modelVersion: String,
    embedding: FloatArray,
    val quality: ProfileQuality,
    val createdAt: Long = System.currentTimeMillis(),
) {
    private val values = normalizeEmbedding(embedding)
    val embedding: FloatArray get() = values.copyOf()
    init { require(contactId.isNotBlank()); require(modelId.isNotBlank()); require(modelVersion.isNotBlank()) }
    fun similarity(other: VoiceProfile): Double? {
        if (modelId != other.modelId || modelVersion != other.modelVersion || values.size != other.values.size) return null
        return values.indices.sumOf { (values[it] * other.values[it]).toDouble() }.coerceIn(-1.0, 1.0)
    }
    override fun toString() = "VoiceProfile(redacted)"
}

fun normalizeEmbedding(value: FloatArray): FloatArray {
    require(value.isNotEmpty() && value.all { it.isFinite() }) { "Invalid voice vector" }
    val norm = sqrt(value.sumOf { it.toDouble() * it })
    require(norm > 1e-8) { "Empty voice vector" }
    return FloatArray(value.size) { (value[it] / norm).toFloat() }
}

class AudioChunk(val sessionId: String, val startSample: Long, val sampleRate: Int, val pcm: FloatArray) {
    init { require(startSample >= 0); require(sampleRate > 0) }
    val startMs: Long get() = startSample * 1000 / sampleRate
    val endMs: Long get() = (startSample + pcm.size) * 1000 / sampleRate
    override fun toString() = "AudioChunk(samples=${pcm.size}, sampleRate=$sampleRate)"
}

data class WordTiming(val text: String, val startMs: Long, val endMs: Long) {
    init { require(startMs >= 0 && endMs >= startMs) }
}

data class AsrResult(
    val segmentId: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<WordTiming> = emptyList(),
    val isFinal: Boolean = false,
    /** False for engines supplying segment boundaries only; no invented word timestamps. */
    val exactWordTimings: Boolean = false,
    /** Approximate token-emission intervals, suitable only for anonymous caption splitting. */
    val emissionWordTimings: Boolean = false,
) {
    init { require(startMs >= 0 && endMs >= startMs) }
    override fun toString() = "AsrResult(final=$isFinal, words=${words.size})"
}

data class SpeakerActivity(
    val sessionSpeakerId: String,
    val startMs: Long,
    val endMs: Long,
    val score: Float? = null,
    val overlap: Boolean = false,
) {
    init { require(startMs >= 0 && endMs >= startMs); require(score == null || score.isFinite()) }
}

data class SpeakerBinding(
    val sessionSpeakerId: String,
    val contactId: String?,
    val source: BindingSource,
    val status: BindingStatus = BindingStatus.CONFIRMED,
)

/** The reader can identify this line, regardless of the user’s selected highlight style. */
fun hasCaptionSpeaker(id: String?, uncertain: Boolean, overlap: Boolean) = id != null && !uncertain && !overlap

data class Caption(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val speakerId: String? = null,
    val contactId: String? = null,
    val isFinal: Boolean = false,
    val overlap: Boolean = false,
    val uncertain: Boolean = false,
    /** Sequential activity slots inside an unsplit interval; never identity or exclusion evidence. */
    val detectedSpeakerIds: List<String> = emptyList(),
    val roleWords: List<WordTiming> = emptyList(),
    val phraseId: String = id,
) {
    init { require(startMs >= 0 && endMs >= startMs) }
    fun isSelf(contact: Contact?) = speakerId == G2Owner.SELF || contact?.isSelf == true
    override fun toString() = "Caption(final=$isFinal, overlap=$overlap)"
}

data class AppPreferences(
    val speakerMode: SpeakerMode = SpeakerMode.LITE,
    val textSizeSp: Int = 26,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val automaticRecognition: Boolean = true,
    val keepScreenOn: Boolean = true,
    val preferredInputId: Int? = null,
    val asrModel: String = "gigaam-v4",
    /** Android device IDs are transient; this policy survives reconnects and distinguishes Auto. */
    val preferBuiltInInput: Boolean = true,
    val g2Enabled: Boolean = false,
    val g2VoiceModel: VoiceModel = VoiceModel.CAM,
    val saveSummaries: Boolean = true,
    val textRetention: Retention = Retention.WEEK,
    val voiceRetention: Retention = Retention.WEEK,
    val bluetoothInputAccepted: Boolean = false,
    val autoFull: Boolean = true,
    val fullRealtimeResults: Set<String> = emptySet(),
    val onboardingComplete: Boolean = false,
    val wearerContactId: String? = null,
    val wearerRmsDb: Float? = null,
    val wearerProfileId: String? = null,
) {
    fun voiceModel(glasses: Boolean) = if (glasses) g2VoiceModel else VoiceModel.CAM

    fun selectWearer(id: String?) = if (id == wearerContactId) this else
        copy(wearerContactId = id, wearerRmsDb = null, wearerProfileId = null)

    /** Never apply a phone RMS or another person's calibration to an incoming glasses stream. */
    fun glassesCalibration(profiles: List<VoiceProfile>, modelId: String = g2VoiceModel.id,
        version: String = g2VoiceModel.version): WearerCalibration? {
        val db = wearerRmsDb?.takeIf { it.isFinite() && it <= 0f } ?: return null
        val profile = profiles.firstOrNull { it.id == wearerProfileId && it.contactId == wearerContactId &&
            it.quality.usable && it.modelId == modelId && it.modelVersion == version } ?: return null
        return WearerCalibration(profile.embedding, db.toDouble())
    }

    // Phone microphone throughput is not a benchmark for the glasses' frame stream.
    fun g2StartMode(fullAvailable: Boolean, dictation: Boolean): SpeakerMode = when {
        speakerMode == SpeakerMode.FULL && !fullAvailable -> SpeakerMode.LITE
        speakerMode == SpeakerMode.TEXT_ONLY && dictation -> SpeakerMode.LITE
        else -> speakerMode
    }

    fun startMode(modelKey: String, fullAvailable: Boolean): SpeakerMode = when {
        !autoFull || speakerMode == SpeakerMode.OWNER -> speakerMode
        fullAvailable && "+$modelKey" in fullRealtimeResults && "-$modelKey" !in fullRealtimeResults -> SpeakerMode.FULL
        else -> SpeakerMode.LITE
    }
}
