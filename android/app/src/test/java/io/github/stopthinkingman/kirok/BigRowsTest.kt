package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupRows
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.LargeText
import io.github.stopthinkingman.kirok.data.db.RecordingSql
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** JDBC has no CursorWindow: a result row over 2 MB fails here as it does on the device. */
private class WindowedSql(val db: BackupTestDb) : BackupSql by db {
    override fun query(sql: String, args: List<Any?>): List<SqlRow> = db.query(sql, args).onEach { row ->
        val bytes = row.values.sumOf { v ->
            when (v) {
                is String -> v.toByteArray().size
                is ByteArray -> v.size
                else -> 8
            }
        }
        if (bytes > WINDOW) throw IllegalStateException("Row too big to fit into CursorWindow")
    }

    companion object {
        const val WINDOW = 2 * 1024 * 1024
    }
}

class BigRowsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    /** Korean (3 bytes each) and emoji (2 UTF-16 units, 1 code point for `substr`): over 3 MB as stored. */
    private val words = (0 until 40_000).map { TranscriptWord(if (it % 7 == 0) "회의록😀" else "안녕하세요", it * 100L, it * 100L + 90, "1") }
    private val transcript = Transcript(text = words.joinToString(" ") { it.text }, words = words, diarized = true)
    private val body = json.encodeToString(Transcript.serializer(), transcript)
    private val text = "안녕하세요 반갑습니다 😀 ".repeat(100_000)

    private fun big(db: BackupTestDb, id: Long = 1, sha: String? = BackupSamples.sha(1)) {
        recording(db, id, sha = sha)
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ?, summaryJson = ? WHERE id = ?", listOf(body, text, "{\"s\":\"$text\"}", id))
        assertTrue(body.toByteArray().size > WindowedSql.WINDOW)
    }

    @Test
    fun wholeRowDoesNotFitAndTheSlicedReadGivesEveryCharacter() {
        val db = BackupTestDb()
        big(db)
        val sql = WindowedSql(db)
        assertTrue(runCatching { sql.query("SELECT * FROM recordings WHERE id = 1") }.isFailure)
        val row = BackupExporter.readRow(sql, 1)!!
        assertEquals(body, row["transcriptJson"])
        assertEquals(text, row["transcriptText"])
        assertEquals("{\"s\":\"$text\"}", row["summaryJson"])
        assertNull(row["userNote"])
        assertNull(BackupExporter.readRow(sql, 99))
        // Nothing of the row is lost: the same columns and values as a read without the limit.
        assertEquals(db.query("SELECT * FROM recordings WHERE id = 1").single(), row.toMap())
        db.close()
    }

    @Test
    fun slicesJoinAtEveryBoundary() {
        for (value in listOf("", "가", "가".repeat(9), "가".repeat(10), "가".repeat(11), "😀".repeat(25), "a😀".repeat(30) + "끝")) {
            val points = value.codePoints().toArray()
            val joined = LargeText.join(10) { from, n ->
                // substr() as SQLite has it: by code points, from 1.
                val start = minOf(from.toInt() - 1, points.size)
                String(points, start, minOf(n, points.size - start))
            }
            assertEquals(value, joined)
        }
        assertNull(LargeText.join(10) { _, _ -> null })
    }

    @Test
    fun listQueriesFitWhereTheWholeRowDoesNot() {
        val db = BackupTestDb()
        big(db)
        db.exec("UPDATE recordings SET tags = '|a|', remoteFileName = 'files/x', deletedAtMs = NULL")
        val sql = WindowedSql(db)
        val queries = listOf(
            RecordingSql.IN_STATES.replace(":states", "'DONE'"), RecordingSql.ALL_ROWS, RecordingSql.WITH_TAGS, RecordingSql.WITH_REMOTE_FILE,
        )
        for (q in queries) {
            val row = sql.query(q).single()
            assertEquals(1L, row["hasTranscript"])
            assertTrue(row.keys.none { it == "transcriptJson" || it == "summaryJson" || it == "transcriptText" })
        }
        db.exec("UPDATE recordings SET state = 'QUEUED', transcriptText = NULL, deletedAtMs = 5")
        assertEquals(0L, sql.query(RecordingSql.TOMBSTONES).single()["hasTranscript"])
        db.exec("UPDATE recordings SET deletedAtMs = NULL")
        assertEquals(1, sql.query(RecordingSql.PENDING_TRANSCRIPTIONS).size)
        db.exec("UPDATE recordings SET state = 'DETECTED', stateReason = 'r'")
        assertEquals(1, sql.query(RecordingSql.WITH_REASON.replace(":reason", "'r'")).size)
        db.close()
    }

    /** A column added to the table must be added to the sliced read, or writing the row back would lose it. */
    @Test
    fun theRowWithoutLargeColumnsHasEveryColumnOfTheTable() {
        val db = BackupTestDb()
        big(db)
        val row = db.query(RecordingSql.WITHOUT_LARGE.replace(":id", "1")).single()
        val columns = BackupTestDb.columns().getValue("recordings")
        assertEquals(columns.sorted(), row.keys.sorted())
        assertEquals(columns.sorted(), BackupRows.RECORDING_COLUMNS.sorted())
        assertTrue(columns.containsAll(RecordingSql.LARGE))
        for (c in RecordingSql.LARGE) assertNull(row[c])
        for (c in columns - RecordingSql.LARGE.toSet()) assertEquals(c, db.query("SELECT `$c` AS v FROM recordings").single()["v"], row[c])
        db.close()
    }

    @Test
    fun aLargeTranscriptCanBeEdited() = runBlocking {
        val db = BackupTestDb()
        big(db)
        val editor = TranscriptEditor(WindowedSql(db))
        editor.setText(1, 0, "고친 문장")
        assertEquals("고친 문장", db.query("SELECT text FROM transcript_edits WHERE recordingId = 1").single()["text"])
        assertNotNull(db.query("SELECT transcriptText FROM recordings WHERE id = 1").single()["transcriptText"])
        db.close()
    }

    @Test
    fun backupAndRestoreOverALargeLocalRow() {
        val src = BackupTestDb()
        big(src)
        val stage = ObjectStaging(tmp.newFolder("stage"))
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(WindowedSql(src), stage, { null }, emptyList(), false), null)
        val manifest = BackupSnapshots.manifest(units.map { it.ref }, globals, io.github.stopthinkingman.kirok.data.backup.DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        // The phone already has it, matched by its audio hash and by its legacy key.
        for (sha in listOf(BackupSamples.sha(1), null)) {
            val dst = BackupTestDb()
            big(dst, id = 7, sha = sha)
            val result = RestoreEngine(WindowedSql(dst), { stage.file(it).inputStream() }, tmp.newFolder()).apply(manifest, RestoreEngine.Options())
            if (sha != null) assertEquals(0, result.inserted)
            assertEquals(body, dst.query("SELECT transcriptJson FROM recordings WHERE id = 7").single()["transcriptJson"])
            dst.close()
        }
        // And into an empty phone, the whole of it arrives.
        val empty = BackupTestDb()
        assertEquals(1, RestoreEngine(WindowedSql(empty), { stage.file(it).inputStream() }, tmp.newFolder()).apply(manifest, RestoreEngine.Options()).inserted)
        assertEquals(body, empty.query("SELECT transcriptJson FROM recordings").single()["transcriptJson"])
        assertEquals(text, empty.query("SELECT transcriptText FROM recordings").single()["transcriptText"])
        src.close(); empty.close()
    }
}
