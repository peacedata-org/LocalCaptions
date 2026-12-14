package org.localcaptions.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import org.localcaptions.core.HistorySize

@Entity(tableName = "history_lines", primaryKeys = ["conversation", "position"], foreignKeys = [ForeignKey(
    entity = SummaryEntity::class, parentColumns = ["id"], childColumns = ["conversation"], onDelete = ForeignKey.CASCADE)])
internal data class HistoryLine(val conversation: String, val position: Int, val speaker: String?, val payload: ByteArray)

@Entity(tableName = "history_voices", primaryKeys = ["conversation", "speaker"], foreignKeys = [ForeignKey(
    entity = SummaryEntity::class, parentColumns = ["id"], childColumns = ["conversation"], onDelete = ForeignKey.CASCADE)])
internal data class HistoryVoice(val conversation: String, val speaker: String, val label: ByteArray?, val vector: ByteArray?,
    val model: String?, val version: String?, val duration: Long, val profileId: String? = null)

@Dao
internal interface HistoryDao {
    @Insert suspend fun insert(line: HistoryLine)
    @Insert suspend fun insert(voice: HistoryVoice)
    @Query("SELECT * FROM history_lines WHERE conversation=:id ORDER BY position") fun lines(id: String): Flow<List<HistoryLine>>
    @Query("SELECT * FROM history_voices WHERE conversation=:id") fun voices(id: String): Flow<List<HistoryVoice>>
    @Query("SELECT * FROM history_voices WHERE conversation=:id AND speaker=:speaker") suspend fun voice(id: String, speaker: String): HistoryVoice?
    @Query("SELECT speaker FROM history_voices JOIN voice_profiles ON profileId=id WHERE conversation=:id") fun attached(id: String): Flow<List<String>>
    @Query("UPDATE history_voices SET label=:label, vector=NULL, profileId=:profile WHERE conversation=:id AND speaker=:speaker")
    suspend fun bind(id: String, speaker: String, label: ByteArray, profile: String?)
    @Query("UPDATE history_voices SET vector=NULL WHERE conversation=:id") suspend fun clearVectors(id: String)
    @Query("""SELECT id, endedAt AS ended, length(encryptedTitle)+length(encryptedBody)+ifnull(length(encryptedCoverageNote),0)
        +ifnull((SELECT sum(length(payload)+ifnull(length(speaker),0)+length(conversation)+16) FROM history_lines WHERE conversation=id),0)
        +ifnull((SELECT sum(ifnull(length(label),0)+length(speaker)+length(conversation)+32) FROM history_voices WHERE conversation=id),0) AS textBytes,
        ifnull((SELECT sum(length(vector)) FROM history_voices WHERE conversation=id),0) AS voiceBytes FROM conversation_summaries""") suspend fun sizes(): List<HistorySize>
}
