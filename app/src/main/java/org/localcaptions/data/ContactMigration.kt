package org.localcaptions.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.localcaptions.core.*

internal fun profileContext(id: String, contactId: String, model: String, version: String) =
    listOf("profile-v1", id, contactId, model, version).joinToString("") { "${it.length}:$it" }

/** Runs inside Room's upgrade transaction. Both the old and new contact IDs authenticate a
 * vector: updating its FK alone would make it unreadable. Keep profile IDs for history links. */
internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val cipher = ProfileCipher()
        val contacts = db.query("SELECT id, encryptedName, isSelf, createdAt, color FROM contacts ORDER BY createdAt, id").use { c ->
            buildList { while (c.moveToNext()) {
                val id = c.getString(0); val clear = cipher.decrypt(c.getBlob(1), "contact-name:$id")
                try { add(Contact(id=id, name=clear.toString(Charsets.UTF_8), isSelf=c.getInt(2)!=0, createdAt=c.getLong(3), color=c.getLong(4))) }
                finally { clear.fill(0) }
            } }
        }
        val owners = duplicateOwners(contacts)
        val used = mutableListOf<Contact>()
        for (c in contacts) {
            val owner = owners.getValue(c.id)
            if (owner == c.id) {
                val hue = if (c.color == 0xFF405774 && used.any { it.color == c.color }) nextContactHue(used) else c.color
                used += c.copy(color=hue)
                db.execSQL("UPDATE contacts SET color=?, isSelf=? WHERE id=?", arrayOf<Any>(hue, if (c.isSelf || ownerName(c.name)) 1 else 0, c.id))
                continue
            }
            val moved = db.query("SELECT id,modelId,modelVersion,encryptedEmbedding FROM voice_profiles WHERE contactId=?", arrayOf(c.id)).use { rows ->
                buildList { while (rows.moveToNext()) {
                    val id = rows.getString(0); val model = rows.getString(1); val version = rows.getString(2)
                    val clear = cipher.decrypt(rows.getBlob(3), profileContext(id,c.id,model,version))
                    try { add(id to cipher.encrypt(clear, profileContext(id,owner,model,version))) } finally { clear.fill(0) }
                } }
            }
            for ((id, blob) in moved) db.execSQL("UPDATE voice_profiles SET contactId=?, encryptedEmbedding=? WHERE id=?", arrayOf(owner,blob,id))
            db.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(c.id))
        }
    }
}
