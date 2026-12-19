package org.localcaptions.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.localcaptions.core.retainedProfiles
import org.localcaptions.core.Contact
import org.localcaptions.core.existingContact
import org.localcaptions.core.ownerName
import org.localcaptions.core.ContactType
import org.localcaptions.core.ProfileQuality
import org.localcaptions.core.VoiceProfile

/** Contacts and consented vectors only. Raw enrollment audio and transcripts are never persisted. */
class ContactRepository internal constructor(internal val database: ContactDatabase) : AutoCloseable {
    constructor(context: Context) : this(Room.databaseBuilder(context.applicationContext, ContactDatabase::class.java, "contacts.db")
        .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
        .build())
    private val dao = database.contacts()
    private val cipher = ProfileCipher()

    val contacts: Flow<List<Contact>> = dao.observeContacts().map { rows -> rows.map(::decode) }.flowOn(Dispatchers.IO)
    val contactChanges = database.invalidationTracker.createFlow("contacts", "voice_profiles")
    suspend fun snapshot() = database.withTransaction { dao.allContacts().map(::decode) to dao.allProfiles().map(::decode) }
    fun observeContacts(): Flow<List<Contact>> = contacts

    /** Returns the existing id for a duplicate creation, never overwriting its settings. */
    suspend fun upsert(contact: Contact): String = database.withTransaction {
        val all = dao.allContacts().map(::decode)
        val duplicate = existingContact(all, contact)
        if (duplicate != null) {
            require(all.none { it.id == contact.id }) { "Контакт с таким именем уже есть" }
            return@withTransaction duplicate.id
        }
        dao.upsertContact(ContactEntity(contact.id,
            cipher.encrypt(contact.name.toByteArray(Charsets.UTF_8), "contact-name:${contact.id}"),
            contact.note?.let { cipher.encrypt(it.toByteArray(Charsets.UTF_8), "contact-note:${contact.id}") },
            contact.color, contact.type.name, contact.isSelf || ownerName(contact.name), contact.createdAt, contact.updatedAt))
        contact.id
    }

    suspend fun delete(contactId: String) = withContext(Dispatchers.IO) {
        // FK cascade removes all encrypted samples and embeddings with the contact.
        dao.deleteContact(contactId)
    }

    suspend fun profiles(contactId: String): List<VoiceProfile> = withContext(Dispatchers.IO) {
        dao.profiles(contactId).map(::decode)
    }

    suspend fun allProfiles(): List<VoiceProfile> = withContext(Dispatchers.IO) { dao.allProfiles().map(::decode) }

    /** A manual name binding is not consent to store a biometric profile. */
    suspend fun saveProfile(profile: VoiceProfile, consent: Boolean) = saveProfiles(listOf(profile), consent)

    /** A multi-window enrollment is all-or-nothing, including validation and SQL failures. */
    suspend fun saveProfiles(profiles: List<VoiceProfile>, consent: Boolean) = withContext(Dispatchers.IO) {
        require(consent) { "Speaker consent required" }
        require(profiles.isNotEmpty() && profiles.all { it.quality.cleanSpeechMs >= 1500 }) { "Insufficient enrollment speech" }
        database.withTransaction { profiles.forEach { insertProtectedProfile(it) } }
    }

    /** Keep one exact glasses vector per wearer. Averaging it with a phone take invalidates its RMS pairing. */
    suspend fun saveCalibration(profile: VoiceProfile, consent: Boolean) = withContext(Dispatchers.IO) {
        require(consent && profile.id.startsWith("g2:") && profile.quality.cleanSpeechMs >= 3000)
        database.withTransaction {
            dao.profiles(profile.contactId).filter { it.id.startsWith("g2:") && it.modelId == profile.modelId && it.modelVersion == profile.modelVersion }.forEach { dao.deleteProfile(it.id) }
            writeProfile(profile)
        }
    }

    internal suspend fun insertProtectedProfile(profile: VoiceProfile): String? {
        val existing = dao.allProfiles().filter {
            !it.id.startsWith("g2:") && it.modelId == profile.modelId && it.modelVersion == profile.modelVersion
        }.map(::decode)
        val retained = retainedProfiles(existing, profile, if (dao.isOwner(profile.contactId)) 16 else 8)
        val ids = retained.mapTo(hashSetOf()) { it.id }
        existing.filter { it.contactId == profile.contactId && it.id !in ids }.forEach { dao.deleteProfile(it.id) }
        retained.filter { p -> existing.none { it.id == p.id } }.forEach { writeProfile(it) }
        return profile.id.takeIf { it in ids }
    }

    private suspend fun writeProfile(profile: VoiceProfile) {
        require(profile.quality.usable) { "Voice sample is not suitable for enrollment" }
        val embedding = profile.embedding
        require(embedding.size <= MAX_DIMENSIONS)
        val bytes = ByteBuffer.allocate(4 + embedding.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(embedding.size); embedding.forEach(::putFloat)
        }.array()
        try {
            dao.insertProfile(ProfileEntity(profile.id, profile.contactId, profile.modelId, profile.modelVersion,
                cipher.encrypt(bytes, profileContext(profile.id, profile.contactId, profile.modelId, profile.modelVersion)),
                profile.quality.cleanSpeechMs, profile.quality.clippingFraction, profile.quality.overlap,
                profile.quality.accepted, profile.createdAt))
        } finally { bytes.fill(0); embedding.fill(0f) }
    }

    suspend fun clearProfiles(id: String) = withContext(Dispatchers.IO) { dao.clearProfiles(id) }

    suspend fun deleteProfile(profileId: String) = withContext(Dispatchers.IO) { dao.deleteProfile(profileId) }

    private fun decode(row: ContactEntity) = Contact(
        id = row.id,
        name = cipher.decrypt(row.encryptedName, "contact-name:${row.id}").toString(Charsets.UTF_8),
        note = row.encryptedNote?.let { cipher.decrypt(it, "contact-note:${row.id}").toString(Charsets.UTF_8) },
        color = row.color, type = ContactType.valueOf(row.type), isSelf = row.isSelf,
        createdAt = row.createdAt, updatedAt = row.updatedAt,
    )

    /** Called inside the history binding transaction. Keep its sample ID, but reauthenticate the
     * ciphertext because its protection context includes the owner. Never touch other samples. */
    internal suspend fun moveHistoryProfile(id: String, owner: String): String? {
        val row = dao.profile(id) ?: return null
        if (row.contactId == owner) return id
        val old = decode(row)
        dao.deleteProfile(id)
        val vector = old.embedding
        return try { insertProtectedProfile(VoiceProfile(id, owner, old.modelId, old.modelVersion, vector, old.quality, old.createdAt)) }
        finally { vector.fill(0f) }
    }

    private fun decode(row: ProfileEntity): VoiceProfile {
        val bytes = cipher.decrypt(row.encryptedEmbedding,
            profileContext(row.id, row.contactId, row.modelId, row.modelVersion))
        try {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val size = buffer.int
            require(size in 1..MAX_DIMENSIONS && bytes.size == 4 + size * 4) { "Invalid protected profile" }
            val vector = FloatArray(size) { buffer.float }
            return try { VoiceProfile(row.id, row.contactId, row.modelId, row.modelVersion, vector,
                ProfileQuality(row.cleanSpeechMs, row.clippingFraction, row.overlap, row.accepted), row.createdAt) }
            finally { vector.fill(0f) }
        } finally { bytes.fill(0) }
    }

    override fun close() { database.close() }

    private companion object { const val MAX_DIMENSIONS = 8192 }
}
