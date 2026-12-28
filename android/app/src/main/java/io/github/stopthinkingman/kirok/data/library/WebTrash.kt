package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.string
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import kotlinx.serialization.Serializable
import java.io.File

/**
 * Which hidden recordings were deleted on the web: their contents stay for 30 days (WEB_LIBRARY_PLAN §4). A deletion on
 * the phone looks the same in the database until it is purged, so the difference is kept in a file, written before the row
 * is hidden. Without a readable file no hidden recording is taken for one of the phone: nothing is purged for 30 days.
 */
class WebTrash(private val sql: BackupSql, private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    /** [deletedAtMs]: that of the row. Another one there means another deletion. */
    @Serializable
    data class Mark(val deletedAtMs: Long, val sinceMs: Long)

    @Serializable
    private data class Stored(val marks: Map<Long, Mark> = emptyMap())

    private fun hidden(): Map<Long, Long> = sql.query(
        "SELECT id, deletedAtMs FROM recordings WHERE deletedAtMs IS NOT NULL AND NOT (state = 'SKIPPED' AND COALESCE(stateReason, '') = ?)",
        listOf(RecordingDeleter.PURGED_REASON),
    ).associate { (it["id"] as Number).toLong() to (it["deletedAtMs"] as Number).toLong() }

    @Synchronized
    fun marks(): Map<Long, Mark> {
        val rows = hidden()
        val stored = runCatching { LibraryJson.decodeFromString(Stored.serializer(), file.readText()).marks }.getOrNull()
        if (stored == null) {
            if (sql.string("SELECT value FROM backup_meta WHERE `key` = ?", listOf(USED)) == null) return emptyMap()
            val now = clock()
            return rows.mapValues { Mark(it.value, now) }.also(::save)
        }
        return stored.filter { (id, m) -> rows[id] == m.deletedAtMs }
    }

    fun ids(): Set<Long> = marks().keys

    /** Before the row is hidden with this [deletedAtMs]. */
    @Synchronized
    fun add(id: Long, deletedAtMs: Long) {
        val now = marks()
        sql.exec("INSERT OR IGNORE INTO backup_meta (`key`, `value`) VALUES (?, '1')", listOf(USED))
        save(now + (id to Mark(deletedAtMs, clock())))
    }

    /**
     * Of one hidden row, asked inside the transaction that would wipe it: the mark is written before the row is hidden, so
     * whoever sees the row sees the mark. Takes no lock, as [add] holds it while it waits for the database.
     */
    fun of(id: Long, deletedAtMs: Long): RecordingDeleter.Web {
        val marks = runCatching { LibraryJson.decodeFromString(Stored.serializer(), file.readText()).marks }.getOrNull()
            ?: return if (sql.string("SELECT value FROM backup_meta WHERE `key` = ?", listOf(USED)) == null) RecordingDeleter.Web.NO else RecordingDeleter.Web.KEPT
        val m = marks[id]?.takeIf { it.deletedAtMs == deletedAtMs } ?: return RecordingDeleter.Web.NO
        return if (clock() - m.sinceMs >= KEEP_MS) RecordingDeleter.Web.EXPIRED else RecordingDeleter.Web.KEPT
    }

    fun expired(): Set<Long> = marks().filterValues { clock() - it.sinceMs >= KEEP_MS }.keys

    private fun save(marks: Map<Long, Mark>) = AtomicText.write(file, LibraryJson.encodeToString(Stored.serializer(), Stored(marks)))

    companion object {
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        private const val USED = "web_trash"
        fun daysLeft(m: Mark, nowMs: Long): Int = ((m.sinceMs + KEEP_MS - nowMs + 86_399_999) / 86_400_000).toInt().coerceIn(0, 30)
    }
}

internal object AtomicText {
    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(file)) throw java.io.IOException("rename")
    }
}
