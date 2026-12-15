package org.localcaptions.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.*

@RunWith(AndroidJUnit4::class)
class SummaryStorageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun summaryRoundTripsEncryptedContentWithNewestFirstAndIndividualDeletion() = runBlocking {
        val repository = SummaryRepository(context)
        val earlier = ConversationSummary(startedAt = 1000, endedAt = 2000, zoneId = "Europe/Moscow",
            title = "Согласовали приём", body = "• Анна: «Приём завтра в 15:30.»", coverageNote = "Ограниченный буфер")
        val later = earlier.copy(id = UUID.randomUUID().toString(), startedAt = 3000, endedAt = 4000,
            title = "Проверить анализы", body = "• Врач: «Проверить анализы в пятницу.»")
        try {
            repository.save(earlier); repository.save(later)
            val own = repository.summaries.first().filter { it.id == earlier.id || it.id == later.id }
            assertEquals(listOf(later, earlier), own)
            SQLiteDatabase.openDatabase(context.getDatabasePath("contacts.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT encryptedTitle, encryptedBody, encryptedCoverageNote FROM conversation_summaries WHERE id = ?",
                    arrayOf(earlier.id)).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertFalse(cursor.getBlob(0).contentEquals(earlier.title.toByteArray()))
                    assertFalse(cursor.getBlob(1).contentEquals(earlier.body.toByteArray()))
                    assertFalse(cursor.getBlob(2).contentEquals(earlier.coverageNote!!.toByteArray()))
                    val cipher = ProfileCipher()
                    val wrongId = "summary-v1:${later.id.length}:${later.id}:5:title"
                    assertThrows(AEADBadTagException::class.java) { cipher.decrypt(cursor.getBlob(0), wrongId) }
                    val wrongField = "summary-v1:${earlier.id.length}:${earlier.id}:4:body"
                    assertThrows(AEADBadTagException::class.java) { cipher.decrypt(cursor.getBlob(0), wrongField) }
                }
            }
            repository.delete(later.id)
            assertFalse(repository.summaries.first().any { it.id == later.id })
            assertEquals(earlier, repository.summaries.first().single { it.id == earlier.id })
        } finally { repository.delete(earlier.id); repository.delete(later.id); repository.close() }
    }

    @Test fun bindingMovesOnlyItsOwnTemporaryVectorAndLabelsAllOccurrences() = runBlocking {
        val contacts = ContactRepository(Room.inMemoryDatabaseBuilder(context, ContactDatabase::class.java).build())
        val history = SummaryRepository(contacts)
        try {
            val now = System.currentTimeMillis()
            val prefs = AppPreferences()
            val summary = ConversationSummary(startedAt = now, endedAt = now, zoneId = "UTC", title = "Тест", body = "…")
            val registry = SpeakerIdRegistry(summary.id).apply { newEpoch() }
            val window = LiteWindow()
            val evidence = (0..19).map { i -> window.accept(AudioChunk(summary.id, i * 1600L, 16000, FloatArray(1600) { .04f }),
                { .68f }, { floatArrayOf(1f, 0f) }, { _, _, _ -> null }) }.last() as LiteWindow.Decision.Evidence
            val a = checkNotNull(LiteVoiceMemory().resolve(evidence, { false }) { registry.resolve("lite:1") })
            assertFalse(evidence.strict)
            val samples = HistorySamples().apply { offerLite(a, evidence, "fixture", "1") }
            val lines = listOf(a, "b", a).mapIndexed { i, speaker -> SummaryUtterance("$i", 0, 100, "…", speakerId = speaker) }
            val contact = Contact(name = "Тест")
            history.saveConversation(summary, lines, samples.take(), prefs)
            assertTrue(history.transcript(summary.id).first().first().hasVoice)
            history.bind(summary.id, a, contact, true, prefs)
            assertEquals(listOf(contact.name, null, contact.name), history.transcript(summary.id).first().map { it.speakerName })
            assertEquals(1, contacts.profiles(contact.id).size)
            history.bind(summary.id, "b", contact, false, prefs)
            assertEquals(1, contacts.profiles(contact.id).size)
            val unrelated = VoiceProfile(contactId = contact.id, modelId = "fixture", modelVersion = "1", embedding = floatArrayOf(0f, 1f), quality = ProfileQuality(2000))
            contacts.saveProfile(unrelated, true)
            val corrected = Contact(name = "Другой")
            history.bind(summary.id, a, corrected, true, prefs)
            assertEquals(listOf(unrelated.id), contacts.profiles(contact.id).map { it.id })
            assertEquals(1, contacts.profiles(corrected.id).size)
            assertArrayEquals(floatArrayOf(1f, 0f), contacts.profiles(corrected.id).single().embedding, .0001f)
            assertEquals(listOf(corrected.name, contact.name, corrected.name), history.transcript(summary.id).first().map { it.speakerName })
            history.delete(summary.id)
            assertTrue(history.transcript(summary.id).first().isEmpty())
            assertEquals(1, contacts.profiles(contact.id).size)
        } finally { contacts.close() }
    }

    @Test fun versionOneMigrationPreservesEncryptedContactsAndProfilesAndAddsEmptyHistory() = runBlocking {
        val name = "migration-summary-${UUID.randomUUID()}.db"
        val cipher = ProfileCipher()
        val protectedName = cipher.encrypt("Старый контакт".toByteArray(), "contact-name:legacy-contact")
        val vector = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putFloat(.6f).putFloat(.8f).array()
        val profileAad = listOf("profile-v1", "legacy-profile", "legacy-contact", "campplus", "1")
            .joinToString("") { "${it.length}:$it" }
        val protectedVector = cipher.encrypt(vector, profileAad)
        vector.fill(0)
        context.openOrCreateDatabase(name, 0, null).use { old ->
            old.execSQL("CREATE TABLE contacts (id TEXT NOT NULL PRIMARY KEY, encryptedName BLOB NOT NULL, encryptedNote BLOB, color INTEGER NOT NULL, type TEXT NOT NULL, isSelf INTEGER NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)")
            old.execSQL("CREATE TABLE voice_profiles (id TEXT NOT NULL PRIMARY KEY, contactId TEXT NOT NULL, modelId TEXT NOT NULL, modelVersion TEXT NOT NULL, encryptedEmbedding BLOB NOT NULL, cleanSpeechMs INTEGER NOT NULL, clippingFraction REAL NOT NULL, overlap INTEGER NOT NULL, accepted INTEGER NOT NULL, createdAt INTEGER NOT NULL, FOREIGN KEY(contactId) REFERENCES contacts(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_voice_profiles_contactId ON voice_profiles(contactId)")
            old.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            old.execSQL("INSERT INTO room_master_table VALUES (42, '196b0516ff07589baf152784bf538f9e')")
            old.execSQL("INSERT INTO contacts VALUES (?, ?, NULL, ?, 'EXCLUDED', 1, 1000, 1000)",
                arrayOf<Any>("legacy-contact", protectedName, 0xFF276A62))
            old.execSQL("INSERT INTO voice_profiles VALUES (?, ?, 'campplus', '1', ?, 2500, 0.0, 0, 1, 1000)",
                arrayOf<Any>("legacy-profile", "legacy-contact", protectedVector))
            old.execSQL("INSERT INTO contacts VALUES (?, ?, NULL, ?, 'NORMAL', 0, 2000, 2000)",
                arrayOf<Any>("duplicate", cipher.encrypt(" Старый КОНТАКТ ".toByteArray(), "contact-name:duplicate"), 0xFF405774))
            val clear = cipher.decrypt(protectedVector, profileAad)
            val second = cipher.encrypt(clear, profileContext("second", "duplicate", "campplus", "1")); clear.fill(0)
            old.execSQL("INSERT INTO voice_profiles VALUES ('second', 'duplicate', 'campplus','1',?,2500,0.0,0,1,2000)", arrayOf(second))
            old.version = 1
        }
        val migrated = Room.databaseBuilder(context, ContactDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).build()
        try {
            assertEquals(5, migrated.openHelper.writableDatabase.version)
            val contact = migrated.contacts().observeContacts().first().single()
            assertEquals("legacy-contact", contact.id)
            assertEquals("EXCLUDED", contact.type)
            assertArrayEquals(protectedName, contact.encryptedName)
            assertEquals("Старый контакт", cipher.decrypt(contact.encryptedName, "contact-name:legacy-contact").toString(Charsets.UTF_8))
            val rows = migrated.contacts().allProfiles()
            assertEquals(2, rows.size)
            val moved = rows.single { it.id == "second" }
            assertEquals(contact.id, moved.contactId)
            val migratedVector = cipher.decrypt(moved.encryptedEmbedding, profileContext("second", contact.id, "campplus", "1"))
            assertArrayEquals(cipher.decrypt(protectedVector, profileAad), migratedVector)
            val profile = rows.single { it.id == "legacy-profile" }
            assertArrayEquals(protectedVector, profile.encryptedEmbedding)
            val restored = cipher.decrypt(profile.encryptedEmbedding, profileAad)
            assertEquals(.6f, ByteBuffer.wrap(restored).order(ByteOrder.LITTLE_ENDIAN).getFloat(4), .0001f)
            restored.fill(0)
            assertTrue(migrated.summaries().observeSummaries().first().isEmpty())
            assertNull(migrated.summaries().observeLatest().first())
            // Delete-all is exercised in the isolated migrated database, never on a user's real history.
            val summary = SummaryEntity("one", 1000, 2000, "UTC", byteArrayOf(1), byteArrayOf(2), "EXTRACTIVE", "test", null)
            migrated.summaries().upsert(summary)
            migrated.summaries().upsert(summary.copy(id = "two", endedAt = 3000))
            assertEquals("two", migrated.summaries().observeLatest().first()!!.id)
            migrated.summaries().deleteAll()
            assertTrue(migrated.summaries().observeSummaries().first().isEmpty())
            assertEquals("legacy-contact", migrated.contacts().observeContacts().first().single().id)
        } finally { migrated.close(); context.deleteDatabase(name) }
    }
}
