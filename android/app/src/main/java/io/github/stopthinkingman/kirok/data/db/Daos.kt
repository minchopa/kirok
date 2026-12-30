package io.github.stopthinkingman.kirok.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.room.Upsert
import io.github.stopthinkingman.kirok.data.model.RecordingState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Dao
interface RecordingDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: RecordingEntity): Long

    @Update
    suspend fun update(entity: RecordingEntity)

    /** Unfiltered (includes tombstones): used by update/transition/delete bookkeeping. A row of any size. */
    suspend fun get(id: Long): RecordingEntity? = wholeOrInParts({ wholeRow(id) }, { rowInParts(id) })

    /** Emits again whenever the table changes; the row itself is read by [get]. */
    fun observe(id: Long): Flow<RecordingEntity?> = observeStamp(id).map { stamp -> stamp?.let { get(id)?.takeIf { it.deletedAtMs == null } } }

    @Query("SELECT updatedAtMs FROM recordings WHERE id = :id AND deletedAtMs IS NULL")
    fun observeStamp(id: Long): Flow<Long?>

    @Query(RecordingSql.WHOLE)
    suspend fun wholeRow(id: Long): RecordingEntity?

    @Query(RecordingSql.WITHOUT_LARGE)
    suspend fun rowWithoutLarge(id: Long): RecordingEntity?

    /** One transaction, so all parts are of the same version of the row. */
    @Transaction
    suspend fun rowInParts(id: Long): RecordingEntity? = rowWithoutLarge(id)?.copy(
        transcriptJson = LargeText.join { from, n -> transcriptJsonPart(id, from, n) },
        transcriptText = LargeText.join { from, n -> transcriptTextPart(id, from, n) },
        summaryJson = LargeText.join { from, n -> summaryJsonPart(id, from, n) },
        summaryText = LargeText.join { from, n -> summaryTextPart(id, from, n) },
        searchExtra = LargeText.join { from, n -> searchExtraPart(id, from, n) },
        userNote = LargeText.join { from, n -> userNotePart(id, from, n) },
    )

    @Query("SELECT substr(transcriptJson, :from, :length) FROM recordings WHERE id = :id")
    suspend fun transcriptJsonPart(id: Long, from: Long, length: Int): String?

    @Query("SELECT substr(transcriptText, :from, :length) FROM recordings WHERE id = :id")
    suspend fun transcriptTextPart(id: Long, from: Long, length: Int): String?

    @Query("SELECT substr(summaryJson, :from, :length) FROM recordings WHERE id = :id")
    suspend fun summaryJsonPart(id: Long, from: Long, length: Int): String?

    @Query("SELECT substr(summaryText, :from, :length) FROM recordings WHERE id = :id")
    suspend fun summaryTextPart(id: Long, from: Long, length: Int): String?

    @Query("SELECT substr(searchExtra, :from, :length) FROM recordings WHERE id = :id")
    suspend fun searchExtraPart(id: Long, from: Long, length: Int): String?

    @Query("SELECT substr(userNote, :from, :length) FROM recordings WHERE id = :id")
    suspend fun userNotePart(id: Long, from: Long, length: Int): String?

    /** Includes tombstones on purpose: a deleted recording must never be detected (and billed) again. */
    suspend fun findByUri(uri: String): RecordingEntity? = idByUri(uri)?.let { get(it) }

    @Query("SELECT id FROM recordings WHERE mediaUri = :uri LIMIT 1")
    suspend fun idByUri(uri: String): Long?

    @Query("SELECT EXISTS(SELECT 1 FROM recordings WHERE mediaUri = :uri AND deletedAtMs IS NULL)")
    suspend fun hasActiveUri(uri: String): Boolean

    /** Includes tombstones (copy/rename of a deleted recording stays deleted). */
    /** Pre-hash location match (§3.3): the same file seen through MediaStore and SAF. v2 rows have no volume (= primary). */
    suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity? =
        idByLocation(volume, relativePath, displayName, sizeBytes)?.let { get(it) }

    @Query(
        "SELECT id FROM recordings WHERE relativePath = :relativePath AND displayName = :displayName AND sizeBytes = :sizeBytes " +
            "AND (volume = :volume OR (volume IS NULL AND :volume = 'external_primary')) LIMIT 1",
    )
    suspend fun idByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): Long?

    @Query("SELECT COUNT(*) FROM recordings WHERE deletedAtMs IS NULL AND (sourceId = :sourceId OR (:treePattern IS NOT NULL AND mediaUri LIKE :treePattern))")
    suspend fun countLiveForSource(sourceId: Long, treePattern: String?): Int

    /** What the app queued by itself: explicit choices, filtered and held rows do not count. */
    @Query(
        "SELECT mediaUri, sourceId, durationMs FROM recordings WHERE createdAtMs > :sinceMs AND sourceId IS NOT NULL " +
            "AND autoEligible = 1 AND state NOT IN ('SKIPPED','DETECTED')",
    )
    suspend fun arrivals(sinceMs: Long): List<io.github.stopthinkingman.kirok.worker.Arrival>

    /** Rows held by the I5 bulk cap (home banner). */
    @Query(RecordingSql.WITH_REASON)
    fun observeWithReason(reason: String): Flow<List<RecordingHead>>

    /** Every row including tombstones (source migration back-fill). */
    @Query(RecordingSql.ALL_ROWS)
    suspend fun allRows(): List<RecordingHead>

    suspend fun findBySha(sha: String): RecordingEntity? = idBySha(sha)?.let { get(it) }

    @Query("SELECT id FROM recordings WHERE audioSha256 = :sha LIMIT 1")
    suspend fun idBySha(sha: String): Long?

    /** Home list without the transcript/summary bodies. */
    @Query(ListSql.ALL)
    fun observeList(): Flow<List<RecordingListItem>>

    @Query(ListSql.WIFI_WAIT_COUNT)
    fun observeWifiWaitCount(): Flow<Int>

    /** Recent diarized transcripts (voice registration: unregistered speakers). */
    suspend fun recentDiarized(limit: Int): List<RecordingEntity> = recentDiarizedIds(limit).mapNotNull { get(it) }

    @Query(
        "SELECT id FROM recordings WHERE deletedAtMs IS NULL AND diarized = 1 AND transcriptJson IS NOT NULL " +
            "ORDER BY COALESCE(recordedAtMs, dateAddedSec * 1000) DESC, id DESC LIMIT :limit",
    )
    suspend fun recentDiarizedIds(limit: Int): List<Long>

    @Query(RecordingSql.IN_STATES)
    suspend fun inStates(states: List<RecordingState>): List<RecordingHead>

    /** On-device jobs still attached to a row in any state, undoable deletions included (their checkpoints are kept). */
    @Query("SELECT interactionId FROM recordings WHERE interactionId LIKE 'dev:%'")
    suspend fun onDeviceJobRefs(): List<String>

    // Include undoable deletions so restoring one cannot authorize a different destination.
    @Query(RecordingSql.PENDING_TRANSCRIPTIONS)
    suspend fun pendingTranscriptions(): List<RecordingHead>

    /** Includes tombstones: their Gemini uploads must still be cleaned up by the orphan sweep. */
    @Query(RecordingSql.WITH_REMOTE_FILE)
    suspend fun withRemoteFile(): List<RecordingHead>

    @Query("SELECT COUNT(*) FROM recordings WHERE state IN (:states) AND deletedAtMs IS NULL")
    fun observeCount(states: List<RecordingState>): Flow<Int>

    /** Hidden (in the trash) or purged tombstones. */
    @Query(RecordingSql.TOMBSTONES)
    suspend fun tombstones(): List<RecordingHead>

    @Query(RecordingSql.TOMBSTONES)
    fun observeTombstones(): Flow<List<RecordingHead>>


    /** §6.7 candidates: FTS OR-prefix hits that are alive and not excluded (re-checked by the pure retriever). */
    @Query(
        "SELECT recordings.id FROM recordings JOIN recordings_fts ON recordings.id = recordings_fts.rowid " +
            "WHERE recordings_fts MATCH :query AND recordings.deletedAtMs IS NULL AND recordings.askExcluded = 0 LIMIT 200",
    )
    suspend fun searchIds(query: String): List<Long>

    /** Everything a multi-recording question may draw from (§6.7 step 1). */
    suspend fun askable(): List<RecordingEntity> = askableIds().mapNotNull { get(it) }

    @Query(Phase2Sql.ASKABLE)
    suspend fun askableIds(): List<Long>

    @Query("UPDATE recordings SET askExcluded = :excluded, updatedAtMs = :now WHERE id = :id AND deletedAtMs IS NULL")
    suspend fun setAskExcluded(id: Long, excluded: Boolean, now: Long)

    @Query(RecordingSql.WITH_TAGS)
    suspend fun withTags(): List<RecordingHead>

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
