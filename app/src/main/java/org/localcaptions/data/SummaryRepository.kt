package org.localcaptions.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.flow.combine
import java.nio.ByteBuffer
import org.json.JSONArray
import org.localcaptions.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.localcaptions.core.ConversationSummary
import org.localcaptions.core.SummarySourceKind

class SummaryRepository private constructor(private val contacts: ContactRepository, private val ownsDb: Boolean) : AutoCloseable {
    constructor(context: Context) : this(ContactRepository(context), true)
    constructor(contacts: ContactRepository) : this(contacts, false)
    private val database = contacts.database
    private val history = database.history()
    private val dao = database.summaries()
    private val cipher = ProfileCipher()

    val summaries: Flow<List<ConversationSummary>> = dao.observeSummaries()
        .map { rows -> rows.map(::decode) }.flowOn(Dispatchers.IO)
    val latest: Flow<ConversationSummary?> = dao.observeLatest().map { it?.let(::decode) }.flowOn(Dispatchers.IO)

    suspend fun save(summary: ConversationSummary) = withContext(Dispatchers.IO) {
        dao.upsert(SummaryEntity(summary.id, summary.startedAt, summary.endedAt, summary.zoneId,
            protect(summary.title, summary.id, "title"),
            protect(summary.body, summary.id, "body"),
            summary.sourceKind.name, summary.engine,
            summary.coverageNote?.let { protect(it, summary.id, "coverage") }))
    }

    suspend fun saveConversation(summary: ConversationSummary, lines: List<SummaryUtterance>, samples: Map<String, VoiceProfile>, prefs: AppPreferences) = withContext(Dispatchers.IO) {
        database.withTransaction {
            save(summary)
            val merged = mergeHistoryVoices(lines, samples)
            merged.forEachIndexed { index, line ->
                val json = JSONArray().put(line.text).put(line.speakerName.orEmpty()).toString()
                history.insert(HistoryLine(summary.id, index, line.speakerId, protect(json, summary.id, "line:$index")))
            }
            for (id in merged.mapNotNull { it.speakerId }.distinct()) {
                val sample = samples[id]
                val protected = sample?.embedding?.let { vector ->
                    val bytes = ByteArray(vector.size * 4)
                    try { ByteBuffer.wrap(bytes).asFloatBuffer().put(vector); cipher.encrypt(bytes, aad(summary.id, "voice:$id")) }
                    finally { vector.fill(0f); bytes.fill(0) }
                }
                history.insert(HistoryVoice(summary.id, id, null, protected, sample?.modelId, sample?.modelVersion, sample?.quality?.cleanSpeechMs ?: 0))
            }
            purge(prefs)
        }
    }

    fun transcript(id: String): Flow<List<SummaryUtterance>> = combine(history.lines(id), history.voices(id), history.attached(id)) { rows, voices, attached ->
        val names = voices.mapNotNull { v -> v.label?.let { v.speaker to unprotect(it, id, "label:${v.speaker}") } }.toMap()
        val available = voices.filter { it.vector != null }.mapTo(attached.toHashSet()) { it.speaker }
        rows.map { row ->
            val json = JSONArray(unprotect(row.payload, id, "line:${row.position}"))
            if (row.speaker == G2Owner.SELF) return@map SummaryUtterance(row.position.toString(), 0, 0, json.getString(0), "Я")
            SummaryUtterance(row.position.toString(), 0, 0, json.getString(0), json.getString(1).ifBlank { null }, speakerId = row.speaker, hasVoice = row.speaker in available)
        }.withHistoryLabels(names)
    }.flowOn(Dispatchers.IO)

    suspend fun bind(id: String, speaker: String, contact: Contact, create: Boolean, prefs: AppPreferences) = withContext(Dispatchers.IO) {
        if (speaker == G2Owner.SELF) return@withContext
        database.withTransaction {
            purge(prefs)
            val voice = history.voice(id, speaker) ?: return@withTransaction
            val owner = if (create) contacts.upsert(contact) else contact.id
            var profileId = voice.profileId
            profileId = profileId?.let { contacts.moveHistoryProfile(it, owner) }
            voice.vector?.let { encrypted ->
                val bytes = cipher.decrypt(encrypted, aad(id, "voice:$speaker"))
                val vector = FloatArray(bytes.size / 4)
                try {
                    ByteBuffer.wrap(bytes).asFloatBuffer().get(vector)
                    val profile = VoiceProfile(contactId = owner, modelId = checkNotNull(voice.model), modelVersion = checkNotNull(voice.version), embedding = vector, quality = ProfileQuality(voice.duration))
                    profileId = contacts.insertProtectedProfile(profile)
                } finally { bytes.fill(0); vector.fill(0f) }
            }
            history.bind(id, speaker, protect(contact.name, id, "label:$speaker"), profileId)
        }
    }

    suspend fun purge(prefs: AppPreferences) = database.withTransaction {
        val expired = historyPurge(history.sizes(), System.currentTimeMillis(), prefs.textRetention, prefs.voiceRetention)
        expired.conversations.forEach { dao.delete(it) }; expired.voices.forEach { history.clearVectors(it) }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { dao.delete(id) }
    suspend fun deleteAll() = withContext(Dispatchers.IO) { dao.deleteAll() }

    private fun decode(row: SummaryEntity) = ConversationSummary(row.id, row.startedAt, row.endedAt,
        row.zoneId, unprotect(row.encryptedTitle, row.id, "title"), unprotect(row.encryptedBody, row.id, "body"),
        SummarySourceKind.valueOf(row.sourceKind), row.engine,
        row.encryptedCoverageNote?.let { unprotect(it, row.id, "coverage") })

    private fun unprotect(bytes: ByteArray, id: String, field: String): String {
        val clear = cipher.decrypt(bytes, aad(id, field))
        return try { clear.toString(Charsets.UTF_8) } finally { clear.fill(0) }
    }

    private fun protect(value: String, id: String, field: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return try { cipher.encrypt(bytes, aad(id, field)) } finally { bytes.fill(0) }
    }
    private fun aad(id: String, field: String) = "summary-v1:${id.length}:$id:${field.length}:$field"
    override fun close() { if (ownsDb) contacts.close() }
}
