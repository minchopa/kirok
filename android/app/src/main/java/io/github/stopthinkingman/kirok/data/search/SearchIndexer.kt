package io.github.stopthinkingman.kirok.data.search

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.Tags
import kotlinx.coroutines.runBlocking

/**
 * Maintains the derived `recordings.searchExtra` column. The write is one column-only UPDATE (never touches updatedAtMs),
 * and the backup trigger fired by that update is rolled back for this recording inside the same transaction so derived
 * indexing never marks a recording dirty for backup. Existing dirty marks keep their original atMs; dirty_seq stays
 * monotonic (it is never rolled back).
 */
class SearchIndexer private constructor(private val backend: Backend) {
    constructor(db: AppDatabase) : this(RoomBackend(db))
    /** JVM tests run the same logic against a real SQLite engine. */
    internal constructor(sql: BackupSql) : this(SqlBackend(sql))

    suspend fun refresh(recordingId: Long) {
        backend.transaction {
            val rec = backend.recording(recordingId) ?: return@transaction
            val value = SearchExtraBuilder.build(
                otherSummaries = backend.summaries(recordingId).filterNot { it.isPrimary }.mapNotNull { it.plainText },
                moments = backend.moments(recordingId),
                aliases = backend.aliases(recordingId),
                tags = Tags.parse(rec.tags),
            )
            if (value == rec.searchExtra) return@transaction
            val dirtyAt = backend.dirtyAt(recordingId)
            backend.setSearchExtra(recordingId, value)
            if (dirtyAt == null) backend.clearDirty(recordingId) else backend.setDirtyAt(recordingId, dirtyAt)
        }
    }

    /** Upgrade/restore backfill: every non-deleted recording, one transaction per recording. */
    suspend fun backfill() {
        for (id in backend.liveIds()) refresh(id)
    }

    internal data class Recording(val tags: String?, val searchExtra: String?)
    internal data class Summary(val plainText: String?, val isPrimary: Boolean)

    internal interface Backend {
        suspend fun <T> transaction(block: suspend () -> T): T
        suspend fun recording(id: Long): Recording?
        suspend fun summaries(recordingId: Long): List<Summary>
        suspend fun moments(recordingId: Long): List<Pair<String?, String?>>
        suspend fun aliases(recordingId: Long): List<String>
        suspend fun setSearchExtra(id: Long, value: String?)
        suspend fun dirtyAt(recordingId: Long): Long?
        suspend fun clearDirty(recordingId: Long)
        suspend fun setDirtyAt(recordingId: Long, atMs: Long)
        suspend fun liveIds(): List<Long>
    }

    private class RoomBackend(private val db: AppDatabase) : Backend {
        private val sql: BackupSql = RoomBackupSql(db)

        override suspend fun <T> transaction(block: suspend () -> T): T = db.withTransaction { block() }

        override suspend fun recording(id: Long): Recording? =
            db.recordings().get(id)?.let { Recording(it.tags, it.searchExtra) }

        override suspend fun summaries(recordingId: Long): List<Summary> =
            db.summaries().listFor(recordingId).map { Summary(it.plainText, it.isPrimary) }

        override suspend fun moments(recordingId: Long): List<Pair<String?, String?>> =
            db.moments().list(recordingId).map { it.text to it.photoText }

        override suspend fun aliases(recordingId: Long): List<String> =
            db.speakerAliases().list(recordingId).map { it.alias }

        override suspend fun setSearchExtra(id: Long, value: String?) = db.recordings().setSearchExtra(id, value)

        override suspend fun dirtyAt(recordingId: Long): Long? =
            sql.query(DIRTY_AT, listOf(recordingId)).firstOrNull()?.get("atMs")?.let { (it as? Number)?.toLong() }

        override suspend fun clearDirty(recordingId: Long) = sql.exec(CLEAR_DIRTY, listOf(recordingId))

        override suspend fun setDirtyAt(recordingId: Long, atMs: Long) = sql.exec(SET_DIRTY_AT, listOf(atMs, recordingId))

        override suspend fun liveIds(): List<Long> =
            sql.query(LIVE_IDS).mapNotNull { (it["id"] as? Number)?.toLong() }
    }

    private class SqlBackend(private val sql: BackupSql) : Backend {
        override suspend fun <T> transaction(block: suspend () -> T): T = sql.tx { runBlocking { block() } }

        private fun rows(query: String, args: List<Any?> = emptyList()): List<SqlRow> = sql.query(query, args)

        override suspend fun recording(id: Long): Recording? =
            rows("SELECT tags, searchExtra FROM recordings WHERE id = ?", listOf(id)).firstOrNull()?.let {
                Recording(it["tags"] as? String, it["searchExtra"] as? String)
            }

        override suspend fun summaries(recordingId: Long): List<Summary> =
            rows("SELECT plainText, isPrimary FROM summaries WHERE recordingId = ? AND isPrimary = 0 ORDER BY createdAtMs, id", listOf(recordingId))
                .map { Summary(it["plainText"] as? String, false) }

        override suspend fun moments(recordingId: Long): List<Pair<String?, String?>> =
            rows("SELECT text, photoText FROM moments WHERE recordingId = ? ORDER BY tMs, id", listOf(recordingId))
                .map { (it["text"] as? String) to (it["photoText"] as? String) }

        override suspend fun aliases(recordingId: Long): List<String> =
            rows("SELECT alias FROM speaker_aliases WHERE recordingId = ? ORDER BY rowid", listOf(recordingId))
                .mapNotNull { it["alias"] as? String }

        override suspend fun setSearchExtra(id: Long, value: String?) =
            sql.exec("UPDATE recordings SET searchExtra = ? WHERE id = ?", listOf(value, id))

        override suspend fun dirtyAt(recordingId: Long): Long? =
            rows(DIRTY_AT, listOf(recordingId)).firstOrNull()?.get("atMs")?.let { (it as? Number)?.toLong() }

        override suspend fun clearDirty(recordingId: Long) = sql.exec(CLEAR_DIRTY, listOf(recordingId))

        override suspend fun setDirtyAt(recordingId: Long, atMs: Long) = sql.exec(SET_DIRTY_AT, listOf(atMs, recordingId))

        override suspend fun liveIds(): List<Long> =
            rows(LIVE_IDS).mapNotNull { (it["id"] as? Number)?.toLong() }
    }

    private companion object {
        const val DIRTY_AT = "SELECT atMs FROM backup_dirty WHERE recordingId = ?"
        const val CLEAR_DIRTY = "DELETE FROM backup_dirty WHERE recordingId = ?"
        const val SET_DIRTY_AT = "UPDATE backup_dirty SET atMs = ? WHERE recordingId = ?"
        const val LIVE_IDS = "SELECT id FROM recordings WHERE deletedAtMs IS NULL ORDER BY id"
    }
}
