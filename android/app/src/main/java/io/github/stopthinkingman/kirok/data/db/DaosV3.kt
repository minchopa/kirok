package io.github.stopthinkingman.kirok.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface WatchSourceDao {
    @Query("SELECT * FROM watch_sources ORDER BY id")
    suspend fun all(): List<WatchSourceEntity>

    @Query("SELECT * FROM watch_sources ORDER BY id")
    fun observeAll(): Flow<List<WatchSourceEntity>>

    @Query("SELECT * FROM watch_sources WHERE id = :id")
    suspend fun get(id: Long): WatchSourceEntity?

    @Insert
    suspend fun insert(e: WatchSourceEntity): Long

    @Update
    suspend fun update(e: WatchSourceEntity)

    @Query("DELETE FROM watch_sources WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM watch_sources")
    suspend fun deleteAll()
}

@Dao
interface ScanLedgerDao {
    @Query("SELECT * FROM scan_ledger WHERE uri = :uri")
    suspend fun get(uri: String): ScanLedgerEntity?

    @Upsert
    suspend fun upsert(e: ScanLedgerEntity)

    @Query("DELETE FROM scan_ledger WHERE seenAtMs < :beforeMs")
    suspend fun deleteOlderThan(beforeMs: Long)
}

@Dao
interface SummaryDao {
    @Query("SELECT * FROM summaries WHERE recordingId = :recordingId ORDER BY isPrimary DESC, createdAtMs, id")
    fun observeFor(recordingId: Long): Flow<List<SummaryEntity>>

    @Query("SELECT * FROM summaries WHERE recordingId = :recordingId ORDER BY isPrimary DESC, createdAtMs, id")
    suspend fun listFor(recordingId: Long): List<SummaryEntity>

    @Query("SELECT * FROM summaries WHERE id = :id")
    suspend fun get(id: Long): SummaryEntity?

    @Query("SELECT * FROM summaries WHERE state IN (:states) ORDER BY id")
    suspend fun inStates(states: List<String>): List<SummaryEntity>

    @Query("SELECT * FROM summaries WHERE recordingId = :recordingId AND templateKey = :templateKey")
    suspend fun find(recordingId: Long, templateKey: String): SummaryEntity?

    @Query("SELECT * FROM summaries WHERE recordingId = :recordingId AND isPrimary = 1 LIMIT 1")
    suspend fun primary(recordingId: Long): SummaryEntity?

    @Query("UPDATE summaries SET isPrimary = 0 WHERE recordingId = :recordingId")
    suspend fun clearPrimary(recordingId: Long)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(e: SummaryEntity): Long

    @Update
    suspend fun update(e: SummaryEntity)

    @Query("DELETE FROM summaries WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface SummaryTemplateDao {
    @Query("SELECT * FROM summary_templates WHERE deletedAtMs IS NULL ORDER BY sortOrder, id")
    fun observeActive(): Flow<List<SummaryTemplateEntity>>

    @Query("SELECT * FROM summary_templates WHERE deletedAtMs IS NULL ORDER BY sortOrder, id")
    suspend fun active(): List<SummaryTemplateEntity>

    /** Includes hidden (deleted) templates: existing chips keep their name. */
    @Query("SELECT * FROM summary_templates WHERE id = :id")
    suspend fun get(id: Long): SummaryTemplateEntity?

    @Insert
    suspend fun insert(e: SummaryTemplateEntity): Long

    @Update
    suspend fun update(e: SummaryTemplateEntity)
}

@Dao
interface MomentDao {
    @Query("SELECT * FROM moments WHERE recordingId = :recordingId ORDER BY tMs, id")
    fun observe(recordingId: Long): Flow<List<MomentEntity>>

    @Query("SELECT * FROM moments WHERE recordingId = :recordingId ORDER BY tMs, id")
    suspend fun list(recordingId: Long): List<MomentEntity>

    @Query("SELECT * FROM moments WHERE sessionId = :sessionId ORDER BY tMs, id")
    fun observeSession(sessionId: Long): Flow<List<MomentEntity>>

    @Query("SELECT * FROM moments WHERE sessionId = :sessionId ORDER BY tMs, id")
    suspend fun listSession(sessionId: Long): List<MomentEntity>

    @Query("SELECT * FROM moments WHERE id = :id")
    suspend fun get(id: Long): MomentEntity?

    @Insert
    suspend fun insert(e: MomentEntity): Long

    @Update
    suspend fun update(e: MomentEntity)

    @Query("DELETE FROM moments WHERE id = :id")
    suspend fun delete(id: Long)

    /** A finished live session hands its moments to the new recording (one of the two ids only). */
    @Query("UPDATE moments SET recordingId = :recordingId, sessionId = NULL WHERE sessionId = :sessionId")
    suspend fun moveSession(sessionId: Long, recordingId: Long)
}

@Dao
interface RecorderSessionDao {
    @Query("SELECT * FROM recorder_sessions WHERE id = :id")
    suspend fun get(id: Long): RecorderSessionEntity?

    @Query("SELECT * FROM recorder_sessions WHERE state != 'DONE' ORDER BY id")
    suspend fun unfinished(): List<RecorderSessionEntity>

    @Insert
    suspend fun insert(e: RecorderSessionEntity): Long

    @Update
    suspend fun update(e: RecorderSessionEntity)

    @Query("DELETE FROM recorder_sessions WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface TranscriptEditDao {
    @Query("SELECT * FROM transcript_edits WHERE recordingId = :recordingId ORDER BY wordStart")
    fun observe(recordingId: Long): Flow<List<TranscriptEditEntity>>

    @Query("SELECT * FROM transcript_edits WHERE recordingId = :recordingId ORDER BY wordStart")
    suspend fun list(recordingId: Long): List<TranscriptEditEntity>

    @Upsert
    suspend fun upsert(e: TranscriptEditEntity)

    @Query("DELETE FROM transcript_edits WHERE recordingId = :recordingId AND wordStart = :wordStart")
    suspend fun delete(recordingId: Long, wordStart: Int)
}

@Dao
interface GlossaryDao {
    @Query("SELECT * FROM glossary_terms ORDER BY pinned DESC, term")
    suspend fun all(): List<GlossaryTermEntity>

    @Query("SELECT * FROM glossary_terms ORDER BY pinned DESC, term")
    fun observeAll(): Flow<List<GlossaryTermEntity>>

    @Query("SELECT COUNT(*) FROM glossary_terms")
    suspend fun count(): Int

    @Query("SELECT * FROM glossary_terms WHERE term = :term LIMIT 1")
    suspend fun byTerm(term: String): GlossaryTermEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(e: GlossaryTermEntity): Long

    @Update
    suspend fun update(e: GlossaryTermEntity)

    @Query("DELETE FROM glossary_terms WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface PolishDao {
    @Query("SELECT * FROM polished_utterances WHERE recordingId = :recordingId ORDER BY wordStart")
    fun observe(recordingId: Long): Flow<List<PolishedUtteranceEntity>>

    @Query("SELECT * FROM polished_utterances WHERE recordingId = :recordingId ORDER BY wordStart")
    suspend fun list(recordingId: Long): List<PolishedUtteranceEntity>

    @Upsert
    suspend fun upsertAll(rows: List<PolishedUtteranceEntity>)

    @Query("DELETE FROM polished_utterances WHERE recordingId = :recordingId")
    suspend fun deleteFor(recordingId: Long)
}

@Dao
interface CollectionDao {
    @Query("SELECT * FROM collections ORDER BY sortOrder, name, id")
    fun observeAll(): Flow<List<CollectionEntity>>

    @Query("SELECT * FROM collections ORDER BY sortOrder, name, id")
    suspend fun all(): List<CollectionEntity>

    @Query("SELECT * FROM collections WHERE id = :id")
    suspend fun get(id: Long): CollectionEntity?

    @Insert
    suspend fun insert(e: CollectionEntity): Long

    @Update
    suspend fun update(e: CollectionEntity)

    @Query(Phase2Sql.DELETE_COLLECTION)
    suspend fun delete(id: Long)

    /** Deleting a collection never deletes recordings: they go back to "미분류" (§6.8). */
    @Query(Phase2Sql.UNASSIGN_COLLECTION)
    suspend fun unassignAll(id: Long)

    @Query("UPDATE recordings SET collectionId = :collectionId, updatedAtMs = :now WHERE id IN (:ids) AND deletedAtMs IS NULL")
    suspend fun move(ids: List<Long>, collectionId: Long?, now: Long)

    @Query(Phase2Sql.CLEAR_SOURCE_COLLECTION)
    suspend fun clearSourceDefaults(id: Long)
}

@Dao
interface AskThreadDao {
    @Query(Phase2Sql.MESSAGES_USING)
    suspend fun messagesUsing(recordingId: Long): List<Long>

    @Query("SELECT * FROM ask_thread_messages WHERE id = :id")
    suspend fun message(id: Long): AskThreadMessageEntity?

    /** The question asked right before an answer in the same thread. */
    @Query(Phase2Sql.QUESTION_BEFORE)
    suspend fun questionBefore(threadId: Long, answerId: Long): Long?

    @Query("DELETE FROM ask_thread_messages WHERE id IN (:ids)")
    suspend fun deleteMessages(ids: List<Long>)

    @Query("SELECT * FROM ask_threads ORDER BY updatedAtMs DESC, id DESC")
    fun observeThreads(): Flow<List<AskThreadEntity>>

    @Query("SELECT * FROM ask_threads WHERE id = :id")
    suspend fun thread(id: Long): AskThreadEntity?

    @Insert
    suspend fun insertThread(e: AskThreadEntity): Long

    @Update
    suspend fun updateThread(e: AskThreadEntity)

    @Query("DELETE FROM ask_threads WHERE id = :id")
    suspend fun deleteThread(id: Long)

    @Query("SELECT * FROM ask_thread_messages WHERE threadId = :threadId ORDER BY id")
    fun observeMessages(threadId: Long): Flow<List<AskThreadMessageEntity>>

    @Query("SELECT * FROM ask_thread_messages WHERE threadId = :threadId ORDER BY id")
    suspend fun messages(threadId: Long): List<AskThreadMessageEntity>

    @Insert
    suspend fun insertMessage(e: AskThreadMessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSources(rows: List<AskThreadSourceEntity>)

    @Query("SELECT * FROM ask_thread_sources WHERE messageId = :messageId")
    suspend fun sourcesOf(messageId: Long): List<AskThreadSourceEntity>

    /** Threads that lost every message (their exchanges were deleted with a recording). */
    @Query(Phase2Sql.DELETE_EMPTY_THREADS)
    suspend fun deleteEmptyThreads()
}

/** Phase 2 SQL shared by the DAOs and the JVM SQLite tests (same strings run in both). */
object Phase2Sql {
    const val UNASSIGN_COLLECTION = "UPDATE recordings SET collectionId = NULL WHERE collectionId = :id"
    const val CLEAR_SOURCE_COLLECTION = "UPDATE watch_sources SET defaultCollectionId = NULL WHERE defaultCollectionId = :id"
    const val DELETE_COLLECTION = "DELETE FROM collections WHERE id = :id"
    const val MESSAGES_USING = "SELECT DISTINCT messageId FROM ask_thread_sources WHERE recordingId = :recordingId"
    const val QUESTION_BEFORE =
        "SELECT id FROM ask_thread_messages WHERE threadId = :threadId AND id < :answerId AND role = 'user' ORDER BY id DESC LIMIT 1"
    const val DELETE_EMPTY_THREADS = "DELETE FROM ask_threads WHERE id NOT IN (SELECT DISTINCT threadId FROM ask_thread_messages)"
    const val ASKABLE = "SELECT id FROM recordings WHERE deletedAtMs IS NULL AND askExcluded = 0 AND transcriptText IS NOT NULL ORDER BY dateAddedSec DESC"
}
