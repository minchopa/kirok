package io.github.stopthinkingman.kirok.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface CorrectionGuessDao {
    @Query("SELECT * FROM correction_guesses WHERE recordingId = :recordingId AND status = 'PENDING' ORDER BY wordStart, id")
    fun observePending(recordingId: Long): Flow<List<CorrectionGuessEntity>>

    @Query("SELECT * FROM correction_guesses WHERE recordingId = :recordingId ORDER BY wordStart, id")
    suspend fun list(recordingId: Long): List<CorrectionGuessEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(e: CorrectionGuessEntity): Long

    @Query("UPDATE correction_guesses SET status = 'ACCEPTED', decidedAtMs = :atMs WHERE id IN (:ids)")
    suspend fun markAccepted(ids: List<Long>, atMs: Long)

    @Query("UPDATE correction_guesses SET status = 'REJECTED', decidedAtMs = :atMs WHERE id IN (:ids) AND status = 'PENDING'")
    suspend fun rejectPending(ids: List<Long>, atMs: Long)

    @Query("DELETE FROM correction_guesses WHERE recordingId = :recordingId AND source = 'glossary' AND status = 'PENDING'")
    suspend fun deletePendingGlossaryAll(recordingId: Long)

    @Query("DELETE FROM correction_guesses WHERE recordingId = :recordingId AND source = 'glossary' AND status = 'PENDING' AND wordStart IN (:wordStarts)")
    suspend fun deletePendingGlossaryFor(recordingId: Long, wordStarts: List<Int>)

    @Query("DELETE FROM correction_guesses WHERE recordingId = :recordingId AND status = 'PENDING' AND wordStart IN (:wordStarts)")
    suspend fun deletePendingFor(recordingId: Long, wordStarts: List<Int>)

    @Query("UPDATE correction_guesses SET status = 'REJECTED', decidedAtMs = :atMs WHERE recordingId = :recordingId AND status = 'ACCEPTED' AND wordStart IN (:wordStarts)")
    suspend fun rejectAcceptedFor(recordingId: Long, wordStarts: List<Int>, atMs: Long)
}

@Dao
interface TermSuggestionDao {
    @Query("SELECT * FROM term_suggestions ORDER BY updatedAtMs DESC, id DESC")
    fun observe(): Flow<List<TermSuggestionEntity>>

    @Query("SELECT * FROM term_suggestions ORDER BY updatedAtMs DESC, id DESC")
    suspend fun all(): List<TermSuggestionEntity>

    @Query("SELECT * FROM term_suggestions WHERE id = :id")
    suspend fun get(id: Long): TermSuggestionEntity?

    @Query("SELECT * FROM term_suggestions WHERE term = :term AND misheard = :misheard LIMIT 1")
    suspend fun byPair(term: String, misheard: String): TermSuggestionEntity?

    @Query("SELECT * FROM term_suggestions WHERE status = 'PENDING' ORDER BY createdAtMs, id")
    suspend fun pendingOldest(): List<TermSuggestionEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(e: TermSuggestionEntity): Long

    @Update
    suspend fun update(e: TermSuggestionEntity)

    @Query("DELETE FROM term_suggestions WHERE id = :id")
    suspend fun delete(id: Long)
}
