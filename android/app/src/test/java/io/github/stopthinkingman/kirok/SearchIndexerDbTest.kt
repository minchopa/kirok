package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.children
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupRows
import io.github.stopthinkingman.kirok.data.backup.BackupRows.with
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupTables
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.UnitObject
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** SearchIndexer against real SQLite: writes searchExtra only, preserves backup dirty marks and never widens them. */
class SearchIndexerDbTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var db: BackupTestDb

    @Before fun setUp() { db = BackupTestDb() }
    @After fun tearDown() { db.close() }

    private fun searchExtra(id: Long): String? = db.query("SELECT searchExtra FROM recordings WHERE id = ?", listOf(id)).single()["searchExtra"] as? String
    private fun dirty(id: Long): Long? = db.query("SELECT atMs FROM backup_dirty WHERE recordingId = ?", listOf(id)).firstOrNull()?.get("atMs")?.let { (it as Number).toLong() }
    private fun seq(): Long = db.count("SELECT CAST(value AS INTEGER) FROM backup_meta WHERE `key` = 'dirty_seq'")

    @Test fun refreshBuildsExtraAndLeavesNewRecordingUnmarked() = runBlocking {
        recording(db, 1)
        children(db, 1)
        db.exec("UPDATE recordings SET tags = ? WHERE id = 1", listOf("업무\n견적"))
        db.exec(
            "INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, plainText, createdAtMs, updatedAtMs) " +
                "VALUES (1, 'builtin:brief', '브리프', '', 'brief', 'DONE', 0, 0, 0, 0, '추가 요약', 2, 2)",
        )
        db.exec("DELETE FROM backup_dirty")
        val beforeSeq = seq()
        val beforeUpdated = db.query("SELECT updatedAtMs FROM recordings WHERE id = 1").single()["updatedAtMs"]
        SearchIndexer(db).refresh(1)
        assertEquals("나\n업무\n견적\n메모 화이트보드\n추가 요약", searchExtra(1))
        assertNull("new recording must not gain a backup dirty mark", dirty(1))
        assertEquals(beforeUpdated, db.query("SELECT updatedAtMs FROM recordings WHERE id = 1").single()["updatedAtMs"])
        assertTrue("dirty_seq only moves forward", seq() >= beforeSeq)
    }

    @Test fun refreshPreservesExistingMarkAndItsTimestamp() = runBlocking {
        recording(db, 1)
        recording(db, 2)
        children(db, 1)
        db.exec("DELETE FROM backup_dirty")
        db.exec("UPDATE recordings SET userNote = '사용자 변경' WHERE id = 1") // trigger marks #1
        val at1 = dirty(1)
        assertNotNull(at1)
        db.exec("INSERT INTO moments (recordingId, tMs, text, origin, createdAtMs) VALUES (1, 15, '추가 메모', 'PLAYBACK', 1)")
        val atAfterChange = dirty(1)
        assertNotNull(atAfterChange)
        val seqBefore = seq()
        SearchIndexer(db).refresh(1)
        assertTrue(searchExtra(1)!!.contains("추가 메모"))
        assertEquals("existing mark time is restored", atAfterChange, dirty(1))
        assertNull("unrelated recording stays unmarked", dirty(2))
        assertTrue(seq() >= seqBefore)
    }

    @Test fun equalValueSkipsWriteAndDirtyTrigger() = runBlocking {
        recording(db, 1)
        children(db, 1)
        db.exec("UPDATE recordings SET tags = ? WHERE id = 1", listOf("업무\n견적"))
        SearchIndexer(db).refresh(1)
        val value = searchExtra(1)
        db.exec("DELETE FROM backup_dirty")
        val updated = db.query("SELECT updatedAtMs FROM recordings WHERE id = 1").single()["updatedAtMs"]
        SearchIndexer(db).refresh(1)
        assertEquals(value, searchExtra(1))
        assertNull(dirty(1))
        assertEquals(updated, db.query("SELECT updatedAtMs FROM recordings WHERE id = 1").single()["updatedAtMs"])
    }

    @Test fun backfillCoversLiveOnlyAndDoesNotIncreaseDirtyCount() = runBlocking {
        recording(db, 1)
        recording(db, 2)
        recording(db, 3, deleted = 5_000L, state = "SKIPPED", reason = "삭제됨", transcript = null)
        children(db, 1)
        db.exec("INSERT INTO moments (recordingId, tMs, text, origin, createdAtMs) VALUES (2, 20, '둘째 메모', 'PLAYBACK', 1)")
        db.exec("DELETE FROM backup_dirty")
        db.exec("UPDATE recordings SET userNote = '기존 변경' WHERE id = 2")
        val at2 = dirty(2)
        assertNotNull(at2)
        val countBefore = db.count("SELECT COUNT(*) FROM backup_dirty")
        SearchIndexer(db).backfill()
        assertEquals("나\n메모 화이트보드", searchExtra(1))
        assertEquals("둘째 메모", searchExtra(2))
        assertNull("deleted recording is not backfilled", searchExtra(3))
        assertEquals(countBefore, db.count("SELECT COUNT(*) FROM backup_dirty"))
        assertEquals(at2, dirty(2))
        assertNull(dirty(1))
    }

    @Test fun exportExcludesSearchExtraAndOldBackupValueIsIgnoredThenRecomputed() = runBlocking {
        assertTrue("searchExtra must be excluded from backups", "searchExtra" in BackupTables.EXCLUDED_COLUMNS.getValue("recordings"))
        val src = BackupTestDb()
        recording(src, 1)
        children(src, 1)
        src.exec("UPDATE recordings SET searchExtra = '파생 검색 문자열' WHERE id = 1")
        val stage = ObjectStaging(tmp.newFolder())
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(src, stage, { null }, emptyList(), includePhotos = false), emptyMap())
        val originalRef = units.first().ref
        val unit = BackupFormat.json.decodeFromString(UnitObject.serializer(), BackupFormat.gunzip(stage.file(originalRef.objectSha).inputStream()))
        assertFalse("new export has no searchExtra", unit.recording.containsKey("searchExtra"))
        // Simulate an older backup unit that still carries the derived field.
        val oldUnit = unit.copy(recording = unit.recording.with("searchExtra" to "옛 백업 검색값"))
        val oldSha = stage.put(BackupFormat.gzip(BackupFormat.json.encodeToString(UnitObject.serializer(), oldUnit))).first
        val manifest = BackupSnapshots.manifest(
            units.map { if (it.ref == originalRef) it.ref.copy(objectSha = oldSha) else it.ref },
            globals, DeviceInfo("0".repeat(32), "test"), 1_765_000_000_000, ByteArray(4),
        )
        val dst = BackupTestDb()
        val result = RestoreEngine(dst, { sha -> stage.file(sha).takeIf { it.isFile }?.inputStream() }, tmp.newFolder())
            .apply(manifest, RestoreEngine.Options())
        assertEquals(1, result.inserted)
        assertNull("old searchExtra value is ignored", dst.query("SELECT searchExtra FROM recordings WHERE id = 1").single()["searchExtra"])
        SearchIndexer(dst).backfill()
        assertEquals("나\n메모 화이트보드", dst.query("SELECT searchExtra FROM recordings WHERE id = 1").single()["searchExtra"])
        // restored legacy row with no extra data also works
        src.close(); dst.close()
    }
}
