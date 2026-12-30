package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.BackupSamples.sha
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the user wrote on this device stays, whatever is restored. */
class RestoreKeepsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val src = BackupTestDb()
    private val dst = BackupTestDb()

    @After fun close() { src.close(); dst.close() }

    private fun restore(times: Int = 1, revive: Boolean = false): RestoreEngine.Result {
        val stage = ObjectStaging(tmp.newFolder())
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(src, stage, { null }, emptyList(), false), null)
        val m: SnapshotManifest = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        val e = RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder())
        return (1..times).map { e.apply(m, RestoreEngine.Options(reviveDeleted = revive)) }.last()
    }

    private fun row(id: Long) = dst.query("SELECT * FROM recordings WHERE id = ?", listOf(id)).single()
    private fun texts(table: String, id: Long) = dst.query("SELECT text FROM $table WHERE recordingId = ? ORDER BY id", listOf(id)).map { it["text"] }

    /** The backup: transcribed, with its own note, tags, star and folder. */
    private fun backup() {
        src.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (5, '백업 폴더', 0, 1)")
        recording(src, 1, note = "백업 메모", collectionId = 5)
        src.exec("UPDATE recordings SET tags = '백업태그', titleEdited = 1, starred = 1, starredAtMs = 9")
        BackupSamples.children(src, 1)
    }

    @Test fun whatWasWrittenBeforeTheTranscriptionStays() {
        backup()
        for (deleted in listOf(null, 3L)) {
            dst.exec("DELETE FROM recordings")
            dst.exec("DELETE FROM collections")
            dst.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (8, '내 폴더', 0, 1)")
            recording(dst, 10, sha = sha(1), state = "QUEUED", transcript = null, note = "내 메모", collectionId = 8, deleted = deleted)
            dst.exec("UPDATE recordings SET starred = 1, starredAtMs = 7, tags = '내태그', title = '내 제목', titleEdited = 1, askExcluded = 1")
            dst.exec("INSERT INTO moments (recordingId, tMs, text, photoPath, origin, createdAtMs) VALUES (10, 1200, '내 순간', 'attachments/10/a.jpg', 'PLAYBACK', 1)")
            assertEquals(1, restore(revive = true).filled)
            val r = row(10)
            assertEquals(
                listOf<Any?>("내 메모", "내태그", "내 제목", 1L, 1L, 7L, 8L, 1L, null),
                listOf("userNote", "tags", "title", "titleEdited", "starred", "starredAtMs", "collectionId", "askExcluded", "deletedAtMs").map { r[it] },
            )
            // The rest comes from the backup.
            assertEquals(listOf<Any?>("DONE", "전사 1 견적서"), listOf(r["state"], r["transcriptText"]))
            assertEquals(setOf<Any?>("내 순간", "메모 화이트보드"), texts("moments", 10).toSet())
            assertEquals("attachments/10/a.jpg", dst.query("SELECT photoPath FROM moments WHERE text = '내 순간'").single()["photoPath"])
            assertEquals(listOf<Any?>("하이라이트"), texts("highlights", 10))
        }
    }

    @Test fun whatIsEmptyHereComesFromTheBackup() {
        backup()
        recording(dst, 10, sha = sha(1), state = "QUEUED", transcript = null, note = "  ")
        // Taken when the backup was made, too: not twice.
        dst.exec("INSERT INTO moments (recordingId, tMs, text, origin, createdAtMs) VALUES (10, 5, '메모 화이트보드', 'PLAYBACK', 1)")
        restore()
        val r = row(10)
        assertEquals(listOf<Any?>("백업 메모", "백업태그", "제목 1", 1L, 1L, 9L), listOf("userNote", "tags", "title", "titleEdited", "starred", "starredAtMs").map { r[it] })
        assertEquals("백업 폴더", dst.query("SELECT name FROM collections WHERE id = ?", listOf(r["collectionId"])).single()["name"])
        assertEquals(listOf<Any?>("메모 화이트보드"), texts("moments", 10))
    }

    @Test fun questionsAreNotRestoredTwice() {
        recording(src, 1)
        src.exec("INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (1, '질문', '{\"kind\":\"all\"}', 1, 1)")
        src.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (1, 1, 'user', 'q', 1)")
        src.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, citationsJson, createdAtMs) VALUES (2, 1, 'assistant', 'a', '{\"citations\":[]}', 1)")
        restore(times = 2)
        fun counts() = listOf("ask_threads", "ask_thread_messages").map { dst.count("SELECT COUNT(*) FROM $it") }
        assertEquals(listOf(1L, 2L), counts())
        // Gone on here since: still the same question.
        dst.exec("INSERT INTO ask_thread_messages (threadId, role, text, createdAtMs) VALUES (1, 'user', '더', 2)")
        restore()
        assertEquals(listOf(1L, 3L), counts())
        // The backup has more of it: nothing of that is lost.
        src.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (3, 1, 'user', '백업에만', 3)")
        restore()
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM ask_thread_messages WHERE text = '백업에만'"))
    }
}
