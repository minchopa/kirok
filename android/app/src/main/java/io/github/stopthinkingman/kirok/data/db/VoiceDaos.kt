package io.github.stopthinkingman.kirok.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface VoiceProfileDao {
    @Query("SELECT * FROM voice_profiles ORDER BY isSelf DESC, name")
    fun observeAll(): Flow<List<VoiceProfileEntity>>

    @Query("SELECT * FROM voice_profiles ORDER BY isSelf DESC, name")
    suspend fun all(): List<VoiceProfileEntity>

    @Query("SELECT * FROM voice_profiles WHERE id = :id")
    suspend fun get(id: Long): VoiceProfileEntity?

    @Query("SELECT * FROM voice_profiles WHERE name = :name LIMIT 1")
    suspend fun byName(name: String): VoiceProfileEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(e: VoiceProfileEntity): Long

    @Update
    suspend fun update(e: VoiceProfileEntity)

    @Query("DELETE FROM voice_profiles WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface VoiceSampleDao {
    @Query("SELECT * FROM voice_samples WHERE profileId = :profileId ORDER BY createdAtMs, id")
    fun observeFor(profileId: Long): Flow<List<VoiceSampleEntity>>

    @Query("SELECT * FROM voice_samples WHERE profileId = :profileId ORDER BY createdAtMs, id")
    suspend fun listForProfile(profileId: Long): List<VoiceSampleEntity>

    @Query("SELECT DISTINCT sourceSpeaker FROM voice_samples WHERE origin = 'auto' AND sourceRecordingId = :recordingId AND sourceSpeaker IS NOT NULL")
    fun observeAutoSpeakers(recordingId: Long): Flow<List<String>>

    @Query("SELECT * FROM voice_samples ORDER BY profileId, createdAtMs, id")
    suspend fun all(): List<VoiceSampleEntity>

    @Insert
    suspend fun insert(e: VoiceSampleEntity): Long

    @Query("DELETE FROM voice_samples WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM voice_samples WHERE profileId = :profileId")
    suspend fun deleteForProfile(profileId: Long)

    @Query("UPDATE voice_samples SET profileId = :to WHERE profileId = :from")
    suspend fun reassign(from: Long, to: Long)

    @Query("SELECT COUNT(*) FROM voice_samples WHERE profileId = :profileId")
    suspend fun countForProfile(profileId: Long): Int
}

@Dao
interface SpeakerVoiceDao {
    @Query("SELECT * FROM speaker_voice WHERE recordingId = :recordingId ORDER BY speaker")
    fun observe(recordingId: Long): Flow<List<SpeakerVoiceEntity>>

    @Query("SELECT * FROM speaker_voice WHERE recordingId = :recordingId ORDER BY speaker")
    suspend fun list(recordingId: Long): List<SpeakerVoiceEntity>

    @Query("SELECT * FROM speaker_voice WHERE recordingId = :recordingId AND speaker = :speaker")
    suspend fun get(recordingId: Long, speaker: String): SpeakerVoiceEntity?

    @Upsert
    suspend fun upsert(e: SpeakerVoiceEntity)

    @Query("UPDATE speaker_voice SET decision = :decision WHERE recordingId = :recordingId AND speaker = :speaker")
    suspend fun setDecision(recordingId: Long, speaker: String, decision: String)

    @Query("UPDATE speaker_voice SET matchedProfileId = NULL WHERE matchedProfileId = :profileId")
    suspend fun clearProfile(profileId: Long)

    /**
     * Before a profile is deleted: speakers recognised as it (matched, or remembered through a linked name, which
     * marks the decision without a matched id) become undecided again, so they can be named and learned anew.
     */
    @Query(
        "UPDATE speaker_voice SET decision = 'none' WHERE decision IN ('auto', 'candidate') AND (matchedProfileId = :profileId OR " +
            "EXISTS (SELECT 1 FROM speaker_aliases a WHERE a.recordingId = speaker_voice.recordingId AND a.speaker = speaker_voice.speaker AND a.profileId = :profileId))",
    )
    suspend fun undecideFor(profileId: Long)

    @Query("UPDATE speaker_voice SET matchedProfileId = :to WHERE matchedProfileId = :from")
    suspend fun reassignProfile(from: Long, to: Long)

    @Query("DELETE FROM speaker_voice WHERE recordingId = :recordingId")
    suspend fun deleteFor(recordingId: Long)
}
