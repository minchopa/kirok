package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.util.Hashing

/** Which recordings the web library and the readable files hold, and which of them changed. */
class LibraryScan(
    private val sql: BackupSql,
    val deviceId: String,
    /** "PC 자동 저장 제외": in none of them. */
    private val excluded: Set<Long>,
    /** Deleted on the web and still kept ([WebTrash]). */
    private val trashed: Set<Long>,
    private val secrets: List<String> = emptyList(),
) {
    enum class Show {
        YES,
        TRASHED,
        /** Not to be judged now (just deleted and still to be undone, or being transcribed again): what is there stays. */
        LEAVE,
        NO,
    }

    /** [key] changes whenever the document may have. */
    data class Entry(val id: Long, val uid: String, val show: Show, val key: String)

    fun entries(): List<Entry> = sql.query(
        "SELECT r.id, r.audioSha256, r.deletedAtMs, r.state, r.stateReason, c.name AS folder, COALESCE(m.seq, 0) AS seq, " +
            "(r.transcriptText IS NOT NULL OR r.transcriptJson IS NOT NULL OR EXISTS (SELECT 1 FROM summaries s WHERE s.recordingId = r.id AND s.resultJson IS NOT NULL)) AS content " +
            "FROM recordings r LEFT JOIN collections c ON c.id = r.collectionId LEFT JOIN library_marks m ON m.recordingId = r.id ORDER BY r.id",
    ).map { r ->
        val id = (r["id"] as Number).toLong()
        val state = r["state"] as String
        val content = (r["content"] as Number).toInt() != 0
        val show = when {
            id in excluded -> Show.NO
            r["deletedAtMs"] == null -> if (content) Show.YES else if (state in UNTOUCHED) Show.NO else Show.LEAVE
            state == "SKIPPED" && r["stateReason"] == RecordingDeleter.PURGED_REASON -> Show.NO
            id in trashed -> if (content) Show.TRASHED else Show.NO
            else -> Show.LEAVE
        }
        Entry(id, LibraryDocs.uid(r["audioSha256"] as? String, deviceId, id), show,
            Hashing.sha256Hex(listOf(FORMAT, r["seq"], show == Show.TRASHED, r["folder"]).joinToString("\n")).take(32))
    }

    /** Null: the recording cannot be read, or holds a key of this device (the backup refuses those too). What is there stays. */
    fun doc(e: Entry): LibraryDoc? {
        val doc = runCatching { LibraryDocs.read(sql, e.id, deviceId, e.show == Show.TRASHED)?.let { LibraryDocs.build(it) } }.getOrNull() ?: return null
        return doc.takeUnless { secrets.isNotEmpty() && BackupSettingsPolicy.leaks(it.encode(), secrets) }
    }

    companion object {
        /** Goes up when documents are made differently: all are made again. */
        private const val FORMAT = 1
        private val UNTOUCHED = setOf("DETECTED", "SKIPPED")

        /**
         * The change marks of the backup are deleted once it has them, so the library keeps its own: the number of the last
         * change per recording. Beside Room's schema like those. No conflict clause in the trigger (see BackupTables.body).
         */
        val STATEMENTS = listOf(
            "CREATE TABLE IF NOT EXISTS `library_marks` (`recordingId` INTEGER PRIMARY KEY NOT NULL, `seq` INTEGER NOT NULL)",
            "CREATE TRIGGER IF NOT EXISTS `library_mark` AFTER INSERT ON `backup_dirty` WHEN NEW.`recordingId` > 0 BEGIN " +
                "DELETE FROM `library_marks` WHERE `recordingId` = NEW.`recordingId`; " +
                "INSERT INTO `library_marks` (`recordingId`, `seq`) VALUES (NEW.`recordingId`, NEW.`atMs`); END",
            // What was answered to an edit of the web, written together with the change: the same edit is not applied twice.
            "CREATE TABLE IF NOT EXISTS `library_edits` (`id` TEXT PRIMARY KEY NOT NULL, `rev` INTEGER NOT NULL, `answer` TEXT NOT NULL, `marks` TEXT NOT NULL)",
        )
    }
}
