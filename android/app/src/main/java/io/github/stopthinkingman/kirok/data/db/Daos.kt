package io.github.stopthinkingman.kirok.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.room.Upsert
import io.github.stopthinkingman.kirok.data.model.RecordingState
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordingDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: RecordingEntity): Long

    @Update
    suspend fun update(entity: RecordingEntity)

    /** Unfiltered (includes tombstones): used by update/transition/delete bookkeeping. */
    @Query("SELECT * FROM recordings WHERE id = :id")
    suspend fun get(id: Long): RecordingEntity?

    @Query("SELECT * FROM recordings WHERE id = :id AND deletedAtMs IS NULL")
    fun observe(id: Long): Flow<RecordingEntity?>

    /** Includes tombstones on purpose: a deleted recording must never be detected (and billed) again. */
    @Query("SELECT * FROM recordings WHERE mediaUri = :uri LIMIT 1")
    suspend fun findByUri(uri: String): RecordingEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM recordings WHERE mediaUri = :uri AND deletedAtMs IS NULL)")
    suspend fun hasActiveUri(uri: String): Boolean

    /** Includes tombstones (copy/rename of a deleted recording stays deleted). */
    /** Pre-hash location match (§3.3): the same file seen through MediaStore and SAF. v2 rows have no volume (= primary). */
    @Query(
        "SELECT * FROM recordings WHERE relativePath = :relativePath AND displayName = :displayName AND sizeBytes = :sizeBytes " +
            "AND (volume = :volume OR (volume IS NULL AND :volume = 'external_primary')) LIMIT 1",
    )
    suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity?

    @Query("SELECT COUNT(*) FROM recordings WHERE deletedAtMs IS NULL AND (sourceId = :sourceId OR (:treePattern IS NOT NULL AND mediaUri LIKE :treePattern))")
    suspend fun countLiveForSource(sourceId: Long, treePattern: String?): Int

    /** What the app queued by itself: explicit choices, filtered and held rows do not count. */
    @Query(
        "SELECT mediaUri, sourceId, durationMs FROM recordings WHERE createdAtMs > :sinceMs AND sourceId IS NOT NULL " +
            "AND autoEligible = 1 AND state NOT IN ('SKIPPED','DETECTED')",
    )
    suspend fun arrivals(sinceMs: Long): List<io.github.stopthinkingman.kirok.worker.Arrival>

    /** Rows held by the I5 bulk cap (home banner). */
    @Query("SELECT * FROM recordings WHERE deletedAtMs IS NULL AND state = 'DETECTED' AND stateReason = :reason ORDER BY id")
    fun observeWithReason(reason: String): kotlinx.coroutines.flow.Flow<List<RecordingEntity>>

    /** Every row including tombstones (source migration back-fill). */
    @Query("SELECT * FROM recordings ORDER BY id")
    suspend fun allRows(): List<RecordingEntity>

    @Query("SELECT * FROM recordings WHERE audioSha256 = :sha LIMIT 1")
    suspend fun findBySha(sha: String): RecordingEntity?

    /** Home list without the transcript/summary bodies. */
    @Query(ListSql.ALL)
    fun observeList(): Flow<List<RecordingListItem>>

    @Query(ListSql.WIFI_WAIT_COUNT)
    fun observeWifiWaitCount(): Flow<Int>

    /** Recent diarized transcripts (voice registration: unregistered speakers). */
    @Query(
        "SELECT * FROM recordings WHERE deletedAtMs IS NULL AND diarized = 1 AND transcriptJson IS NOT NULL " +
            "ORDER BY COALESCE(recordedAtMs, dateAddedSec * 1000) DESC, id DESC LIMIT :limit",
    )
    suspend fun recentDiarized(limit: Int): List<RecordingEntity>

    @Query(
        "SELECT recordings.* FROM recordings JOIN recordings_fts ON recordings.id = recordings_fts.rowid " +
            "WHERE recordings_fts MATCH :query AND recordings.deletedAtMs IS NULL ORDER BY recordings.dateAddedSec DESC",
    )
    fun search(query: String): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM recordings WHERE state IN (:states) AND deletedAtMs IS NULL ORDER BY id")
    suspend fun inStates(states: List<RecordingState>): List<RecordingEntity>

    /** On-device jobs still attached to a row in any state, undoable deletions included (their checkpoints are kept). */
    @Query("SELECT interactionId FROM recordings WHERE interactionId LIKE 'dev:%'")
    suspend fun onDeviceJobRefs(): List<String>

    // Include undoable deletions so restoring one cannot authorize a different destination.
    @Query("SELECT * FROM recordings WHERE state IN ('QUEUED','RETRYING','UPLOADING') AND interactionId IS NULL AND transcriptText IS NULL")
    suspend fun pendingTranscriptions(): List<RecordingEntity>

    /** Includes tombstones: their Gemini uploads must still be cleaned up by the orphan sweep. */
    @Query("SELECT * FROM recordings WHERE remoteFileName IS NOT NULL ORDER BY id")
    suspend fun withRemoteFile(): List<RecordingEntity>

    @Query("SELECT COUNT(*) FROM recordings WHERE state IN (:states) AND deletedAtMs IS NULL")
    fun observeCount(states: List<RecordingState>): Flow<Int>

    /** Hidden (soft-deleted, not yet purged) or purged tombstones. */
    @Query("SELECT * FROM recordings WHERE deletedAtMs IS NOT NULL ORDER BY id")
    suspend fun tombstones(): List<RecordingEntity>

    @Query("SELECT COUNT(*) FROM recordings WHERE deletedAtMs IS NOT NULL")
    fun observeTombstoneCount(): Flow<Int>

    /** §6.7 candidates: FTS OR-prefix hits that are alive and not excluded (re-checked by the pure retriever). */
    @Query(
        "SELECT recordings.id FROM recordings JOIN recordings_fts ON recordings.id = recordings_fts.rowid " +
            "WHERE recordings_fts MATCH :query AND recordings.deletedAtMs IS NULL AND recordings.askExcluded = 0 LIMIT 200",
    )
    suspend fun searchIds(query: String): List<Long>

    /** Everything a multi-recording question may draw from (§6.7 step 1). */
    @Query(Phase2Sql.ASKABLE)
    suspend fun askable(): List<RecordingEntity>

    @Query("UPDATE recordings SET askExcluded = :excluded, updatedAtMs = :now WHERE id = :id AND deletedAtMs IS NULL")
    suspend fun setAskExcluded(id: Long, excluded: Boolean, now: Long)

    @Query("SELECT * FROM recordings WHERE tags IS NOT NULL AND deletedAtMs IS NULL")
    suspend fun withTags(): List<RecordingEntity>

    @Query("SELECT tags FROM recordings WHERE tags IS NOT NULL AND deletedAtMs IS NULL")
    fun observeAllTags(): Flow<List<String>>

    @Query("UPDATE recordings SET transcriptRev = transcriptRev + 1, updatedAtMs = :now WHERE id IN (:ids)")
    suspend fun bumpTranscriptRev(ids: List<Long>, now: Long)

    /** v0.10.0 home search: bound-argument LIKE query built by [io.github.stopthinkingman.kirok.data.search.SearchQuery]. */
    @RawQuery(observedEntities = [RecordingEntity::class])
    fun searchRaw(q: SupportSQLiteQuery): Flow<List<RecordingListItem>>

    /** Search-index write: only the derived column, never updatedAtMs. */
    @Query("UPDATE recordings SET searchExtra = :value WHERE id = :id")
    suspend fun setSearchExtra(id: Long, value: String?)

    @Query("SELECT id FROM recordings WHERE deletedAtMs IS NULL ORDER BY id")
    suspend fun liveIds(): List<Long>
}

@Dao
interface AskMessageDao {
    @Insert
    suspend fun insert(m: AskMessageEntity): Long

    @Query("SELECT * FROM ask_messages WHERE recordingId = :recordingId ORDER BY createdAtMs, id")
    fun observe(recordingId: Long): Flow<List<AskMessageEntity>>

    @Query("SELECT * FROM ask_messages WHERE recordingId = :recordingId ORDER BY createdAtMs, id")
    suspend fun list(recordingId: Long): List<AskMessageEntity>

    @Query("DELETE FROM ask_messages WHERE recordingId = :recordingId")
    suspend fun deleteFor(recordingId: Long)
}

@Dao
interface HighlightDao {
    @Insert
    suspend fun insert(h: HighlightEntity): Long

    @Query("SELECT * FROM highlights WHERE recordingId = :recordingId ORDER BY startMs")
    fun observe(recordingId: Long): Flow<List<HighlightEntity>>

    @Query("DELETE FROM highlights WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM highlights WHERE recordingId = :recordingId AND startMs = :startMs")
    suspend fun deleteAt(recordingId: Long, startMs: Long)

    @Query("DELETE FROM highlights WHERE recordingId = :recordingId")
    suspend fun deleteFor(recordingId: Long)
}

@Dao
interface SpeakerAliasDao {
    @Upsert
    suspend fun upsert(alias: SpeakerAliasEntity)

    @Query("DELETE FROM speaker_aliases WHERE recordingId = :recordingId AND speaker = :speaker")
    suspend fun delete(recordingId: Long, speaker: String)

    @Query("SELECT * FROM speaker_aliases WHERE recordingId = :recordingId")
    fun observe(recordingId: Long): Flow<List<SpeakerAliasEntity>>

    @Query("SELECT * FROM speaker_aliases WHERE recordingId = :recordingId")
    suspend fun list(recordingId: Long): List<SpeakerAliasEntity>

    @Query("DELETE FROM speaker_aliases WHERE recordingId = :recordingId")
    suspend fun deleteFor(recordingId: Long)

    /** Name presets for the speaker sheet: most used aliases across recordings (§6.4, no extra storage). */
    @Query("SELECT alias FROM speaker_aliases WHERE origin='user' AND alias != '' GROUP BY alias ORDER BY COUNT(*) DESC, alias LIMIT :limit")
    suspend fun topAliases(limit: Int = 12): List<String>

    @Query("SELECT DISTINCT recordingId FROM speaker_aliases WHERE profileId = :profileId")
    suspend fun recordingIdsForProfile(profileId: Long): List<Long>

    @Query("UPDATE speaker_aliases SET alias = :alias WHERE profileId = :profileId AND origin = 'voice'")
    suspend fun renameVoiceAliases(profileId: Long, alias: String)

    /** The voice of this name was deleted. Where it was never learned, the name now says so too: only an explicit tap learns it. */
    @Query("UPDATE speaker_aliases SET origin = 'voice' WHERE alias = :name AND origin = 'user' AND profileId IS NULL")
    suspend fun markVoiceDeleted(name: String)

    @Query("UPDATE speaker_aliases SET profileId = NULL WHERE profileId = :profileId")
    suspend fun clearProfileLinks(profileId: Long)

    @Query("UPDATE speaker_aliases SET profileId = :to WHERE profileId = :from")
    suspend fun reassignProfile(from: Long, to: Long)

    @Query("SELECT * FROM speaker_aliases WHERE profileId = :profileId")
    suspend fun listForProfile(profileId: Long): List<SpeakerAliasEntity>
}

@Dao
interface CostLedgerDao {
    @Insert
    suspend fun insert(entry: CostLedgerEntity): Long

    @Query("SELECT COALESCE(SUM(costMicros), 0) FROM cost_ledger WHERE monthKey = :monthKey")
    suspend fun totalForMonth(monthKey: String): Long

    @Query("SELECT COALESCE(SUM(costMicros), 0) FROM cost_ledger WHERE monthKey = :monthKey")
    fun observeTotalForMonth(monthKey: String): Flow<Long>

    @Query("SELECT COUNT(*) FROM cost_ledger WHERE interactionId = :interactionId")
    suspend fun countForInteraction(interactionId: String): Int

    @Query("SELECT * FROM cost_ledger WHERE recordingId = :recordingId AND interactionId IS NULL ORDER BY id LIMIT 1")
    suspend fun openReservation(recordingId: Long): CostLedgerEntity?

    @Query("SELECT * FROM cost_ledger WHERE interactionId = :interactionId LIMIT 1")
    suspend fun byInteraction(interactionId: String): CostLedgerEntity?

    @Query("SELECT COALESCE(SUM(costMicros), 0) FROM cost_ledger WHERE recordingId = :recordingId AND interactionId IS NOT NULL")
    suspend fun chargedFor(recordingId: Long): Long

    @Query("UPDATE cost_ledger SET interactionId = :interactionId WHERE id = :id")
    suspend fun attachInteraction(id: Long, interactionId: String)

    @Query("UPDATE cost_ledger SET costMicros = :cost WHERE id = :id")
    suspend fun updateCost(id: Long, cost: Long)

    @Query("DELETE FROM cost_ledger WHERE id = :id")
    suspend fun delete(id: Long)
}
