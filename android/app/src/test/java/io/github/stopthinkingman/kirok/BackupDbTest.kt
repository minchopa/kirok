package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.children
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.BackupSamples.sha
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupTables
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectSource
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import io.github.stopthinkingman.kirok.data.backup.UnitObject
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.DbGuards
import io.github.stopthinkingman.kirok.data.db.DbMigrations
import io.github.stopthinkingman.kirok.data.db.TombstoneTables
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** §8.3 integration on a real SQLite engine: I-1, I-2, I-4, I-5, I-6, I-8 (+ U-15 marks left by a concurrent change). */
class BackupDbTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var a: BackupTestDb
    private lateinit var b: BackupTestDb
    private lateinit var stage: ObjectStaging
    private lateinit var photosA: File
    private lateinit var photosB: File

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0, 6, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
        0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 0xFF.toByte(), 0xD9.toByte())

    @Before
    fun setUp() {
        a = BackupTestDb()
        b = BackupTestDb()
        stage = ObjectStaging(tmp.newFolder("stage"))
        photosA = tmp.newFolder("photosA")
        photosB = tmp.newFolder("photosB")
        // Source device: globals, a full recording, a legacy row, a tombstone, a cross-recording thread.
        a.exec("INSERT INTO summary_templates (id, name, icon, instructions, sectionsJson, language, includeMindmap, sortOrder, createdAtMs, updatedAtMs) VALUES (4, '견적', 'notes', '견적 요약', '[]', '', 1, 0, 1, 1)")
        a.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (2, '거래처', 0, 1)")
        a.exec("INSERT INTO glossary_terms (id, term, pinned, createdAtMs) VALUES (1, '키록', 0, 1)")
        recording(a, 1, note = "메모 납품", collectionId = 2)
        children(a, 1)
        a.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs, resultJson) VALUES (1, 'custom:4', '견적', 'h', 'custom', 'DONE', 0, 0, 0, 0, 1, 1, '{}')")
        File(photosA, "1").mkdirs(); File(photosA, "1/p.jpg").writeBytes(jpeg)
        a.exec("INSERT INTO moments (recordingId, tMs, text, photoPath, origin, createdAtMs) VALUES (1, 9, '사진', '1/p.jpg', 'LIVE', 2)")
        recording(a, 2, sha = null, name = "Old.m4a")
        recording(a, 3, deleted = 5, state = "SKIPPED", reason = "삭제됨", transcript = null)
        a.exec("INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (1, '질문', '{\"kind\":\"selected\",\"ids\":[1]}', 1, 1)")
        a.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (1, 1, 'user', '언제?', 1)")
        a.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, citationsJson, createdAtMs) VALUES (2, 1, 'assistant', '내일', '{\"citations\":[{\"recordingId\":1,\"title\":\"t\"}]}', 1)")
        a.exec("INSERT INTO ask_thread_sources (messageId, recordingId, cited) VALUES (2, 1, 1)")
        a.exec("INSERT INTO cost_ledger (recordingId, monthKey, audioMs, costMicros, interactionId, createdAtMs) VALUES (1, '2026-12', 60000, 3200, 'int-1', 1)")
        a.exec("INSERT INTO cost_ledger (recordingId, monthKey, audioMs, costMicros, createdAtMs) VALUES (1, '2026-12', 60000, 3200, 1)")
    }

    @After
    fun tearDown() { a.close(); b.close() }

    private fun export(db: BackupTestDb, photos: File, staging: ObjectStaging = stage): SnapshotManifest {
        val ex = BackupExporter(db, staging, { File(photos, it) }, emptyList(), includePhotos = true)
        val (units, globals) = BackupSnapshots.exportAll(ex, emptyMap())
        return BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32), "test"), 1_765_000_000_000, ByteArray(4))
    }

    private fun engine(db: BackupTestDb, src: ObjectSource = ObjectSource { stage.file(it).takeIf(File::isFile)?.inputStream() }) =
        RestoreEngine(db, src, photosB, clock = { 1_765_000_100_000 })

    /**
     * Unit objects without what a restore changes on purpose: `src_uri` (B1), `autoEligible` (always false after B2/R-4)
     * and the photo hash (photos are re-sanitized, so an EXIF photo comes back as different bytes; checked separately).
     */
    private fun units(m: SnapshotManifest, s: ObjectStaging = stage): Map<String, JsonObject> = m.units.associate { u ->
        val unit = BackupFormat.json.decodeFromString(UnitObject.serializer(), BackupFormat.gunzip(s.file(u.objectSha).inputStream()))
        val rec = JsonObject(unit.recording - "autoEligible")
        val kids = unit.children.mapValues { (_, rows) -> rows.map { JsonObject(it - "photo") } }
        u.key to (BackupFormat.json.encodeToJsonElement(UnitObject.serializer(), unit.copy(srcUri = null, recording = rec, children = kids)) as JsonObject)
    }

    private fun dump(db: BackupTestDb): Map<String, List<Map<String, Any?>>> =
        BackupTestDb.columns().keys.filter { it != "recordings_fts" }.associateWith { db.query("SELECT * FROM `$it` ORDER BY rowid") }

    @Test
    fun i1_exportRestoreExportIsIdentityOnAnEmptyDevice() {
        val m = export(a, photosA)
        val r = engine(b).apply(m, RestoreEngine.Options())
        assertEquals(2, r.inserted); assertEquals(1, r.tombstones)
        engine(b).finishPhotos()
        // ids kept on an empty device
        assertEquals(listOf(1L, 2L, 3L), b.query("SELECT id FROM recordings ORDER BY id").map { it["id"] })
        assertEquals(1L, b.count("SELECT COUNT(*) FROM summary_templates WHERE id = 4"))
        val again = export(b, photosB, ObjectStaging(tmp.newFolder("stage2")))
        val first = units(m)
        val second = units(again, ObjectStaging(File(tmp.root, "stage2")))
        assertEquals(first.keys, second.keys)
        // The restored state is normalized (B2) — the DONE rows of this sample stay DONE — and the audio URI is never
        // the backup's (src_uri left out of the comparison): everything else is identical.
        for (k in first.keys) assertEquals("unit $k", first[k], second[k])
        assertTrue(b.query("SELECT mediaUri FROM recordings").all { (it["mediaUri"] as String).startsWith("kirok-restored://") })
        // photo moved to attachments/<new id>/<uuid>.jpg, sanitized (EXIF gone)
        val path = b.query("SELECT photoPath FROM moments WHERE photoPath IS NOT NULL").single()["photoPath"] as String
        assertTrue(path.matches(Regex("^1/[0-9a-f-]{36}\\.jpg$")))
        val restored = File(photosB, path).readBytes()
        assertFalse(io.github.stopthinkingman.kirok.data.moments.JpegSanitizer.hasMetadata(restored))
        assertTrue(io.github.stopthinkingman.kirok.data.moments.JpegSanitizer.strip(jpeg)!!.contentEquals(restored))
        assertEquals(1, again.counts.photos)
        // run-time columns never travel
        val rec = b.query("SELECT interactionId, remoteFileName, bridgeJobId, attempts FROM recordings WHERE id = 1").single()
        assertEquals(listOf(null, null, null, 0L), rec.values.toList())
        // only the confirmed ledger row; cross-recording thread with its citation
        assertEquals(1L, b.count("SELECT COUNT(*) FROM cost_ledger"))
        assertEquals(2L, b.count("SELECT COUNT(*) FROM ask_thread_messages"))
        assertEquals(1L, b.count("SELECT COUNT(*) FROM ask_thread_sources WHERE recordingId = 1"))
    }

    @Test
    fun i2_ftsSearchWorksAfterRestore() {
        engine(b).apply(export(a, photosA), RestoreEngine.Options())
        fun hits(q: String) = b.query("SELECT rowid FROM recordings_fts WHERE recordings_fts MATCH ?", listOf(q)).map { it["rowid"] }
        assertEquals(listOf(1L), hits("\"납품*\"")) // note
        assertTrue(1L in hits("\"견적서*\"")) // transcript
        assertTrue(1L in hits("\"납기*\"")) // summary text
    }

    @Test
    fun i4_failureInsideTheTransactionLeavesTheDatabaseUnchanged() {
        val m = export(a, photosA)
        recording(b, 7, sha = sha(77), note = "기존") // a non-empty target
        val before = dump(b)
        var reads = 0
        val failing = ObjectSource { sha ->
            if (m.units.any { it.objectSha == sha } && ++reads == 2) throw IOException("disk gone")
            stage.file(sha).inputStream()
        }
        val r = runCatching { engine(b, failing).apply(m, RestoreEngine.Options()) }
        assertTrue(r.isFailure)
        assertEquals(before, dump(b))
        assertNull(engine(b).committedSnapshot())
    }

    @Test
    fun i8_restartAfterCommitFinishesPhotosAndBeforeCommitKeepsDbUnchanged() {
        val m = export(a, photosA)
        // killed right after the commit, before the photo moves
        engine(b).apply(m, RestoreEngine.Options())
        assertEquals(0, photosB.walk().count { it.isFile })
        val restarted = engine(b)
        assertEquals(m.snapshotId, restarted.committedSnapshot())
        assertTrue(restarted.recover(m.snapshotId))
        assertEquals(1, photosB.walk().count { it.isFile && it.name.endsWith(".jpg") })
        assertNull(restarted.committedSnapshot())
        assertTrue(restarted.pendingPlan().isEmpty())
        // killed before the commit: nothing was written, recovery says "rolled back"
        val c = BackupTestDb()
        val before = dump(c)
        val dying = ObjectSource { sha -> if (sha == m.globals.ledger) throw IOException("killed") else stage.file(sha).inputStream() }
        assertTrue(runCatching { engine(c, dying).apply(m, RestoreEngine.Options()) }.isFailure)
        assertFalse(engine(c).recover(m.snapshotId))
        assertEquals(before, dump(c))
        c.close()
    }

    // ---- I-5 / I-6 (A-0 on the JVM: Room's on-open validation itself is the androidTest BackupAuxTableTest)

    @Test
    fun i5_migrationsPassWithAuxTablesAndTriggers() {
        // fresh v1 → migrations → DbGuards on open (what Room does), then the guards a second time (every open)
        val file = tmp.newFile("v1.db").also { it.delete() }
        val raw = java.sql.DriverManager.getConnection("jdbc:sqlite:${file.path}")
        raw.createStatement().use { st ->
            for (e in (BackupTestDb.schema(1)["entities"] as kotlinx.serialization.json.JsonArray).map { it as JsonObject }) {
                val t = (e["tableName"] as kotlinx.serialization.json.JsonPrimitive).content
                st.execute((e["createSql"] as kotlinx.serialization.json.JsonPrimitive).content.replace("\${TABLE_NAME}", t))
                (e["indices"] as? kotlinx.serialization.json.JsonArray)?.forEach {
                    st.execute(((it as JsonObject)["createSql"] as kotlinx.serialization.json.JsonPrimitive).content.replace("\${TABLE_NAME}", t))
                }
            }
            st.execute("INSERT INTO recordings (id, mediaUri, displayName, relativePath, mimeType, source, sizeBytes, durationMs, dateAddedSec, audioSha256, state, autoEligible, summaryTemplate, todoCount, diarized, attempts, costMicros, createdAtMs, updatedAtMs) VALUES (1, 'u', 'a', 'Recordings/', 'audio/mp4', 'VOICE', 1, 1, 1, 's', 'DONE', 1, 'AUTO', 0, 0, 0, 0, 1, 1)")
            DbMigrations.V1_TO_V2.forEach(st::execute)
            DbMigrations.V2_TO_V3.forEach(st::execute)
            st.execute(AppDatabase.ADD_ORIGIN)
            io.github.stopthinkingman.kirok.data.db.DbMigrationsV5.STATEMENTS.forEach(st::execute)
            io.github.stopthinkingman.kirok.data.db.DbMigrationsV6.STATEMENTS.forEach(st::execute)
            // An installed v0.10.1 has its triggers when the update adds columns to voice_samples.
            BackupTables.STATEMENTS.forEach(st::execute)
            io.github.stopthinkingman.kirok.data.db.DbMigrationsV7.STATEMENTS.forEach(st::execute)
            repeat(2) { DbGuards.ON_OPEN.forEach(st::execute) }
        }
        raw.close()
        val migrated = BackupTestDb(file)
        val fresh = BackupTestDb()
        fun tables(d: BackupTestDb) = d.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE '%_fts_%' ORDER BY name").map { it["name"] }
        assertEquals(tables(fresh), tables(migrated))
        assertTrue(BackupTables.DIRTY in tables(migrated) && BackupTables.META in tables(migrated))
        // Room validates declared tables only: their columns are untouched by the aux objects
        for (t in BackupTestDb.columns().keys) {
            fun cols(d: BackupTestDb) = d.query("PRAGMA table_info(`$t`)").map { listOf(it["name"], it["type"], it["notnull"], it["pk"]) }.sortedBy { it[0].toString() }
            assertEquals("columns of $t", cols(fresh), cols(migrated))
        }
        // a later column migration still works with the triggers in place (speaker_aliases has triggers)
        val v3 = BackupTestDb(guards = false)
        v3.exec("DROP TABLE speaker_aliases")
        v3.exec("CREATE TABLE IF NOT EXISTS `speaker_aliases` (`recordingId` INTEGER NOT NULL, `speaker` TEXT NOT NULL, `alias` TEXT NOT NULL, PRIMARY KEY(`recordingId`, `speaker`), FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        DbGuards.ON_OPEN.forEach { v3.exec(it) }
        v3.exec(AppDatabase.ADD_ORIGIN)
        recording(v3, 1)
        v3.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias) VALUES (1, 'spk0', '나')")
        assertEquals("user", v3.query("SELECT origin FROM speaker_aliases").single()["origin"])
        listOf(migrated, fresh, v3).forEach { it.close() }
    }

    private fun marks(db: BackupTestDb) = db.query("SELECT recordingId FROM backup_dirty ORDER BY recordingId").map { it["recordingId"] as Long }
    private fun clear(db: BackupTestDb) = db.exec("DELETE FROM backup_dirty")

    @Test
    fun i6_everyChildTableMarksItsRecordingWithRoomStatementForms() {
        val d = BackupTestDb()
        recording(d, 1)
        recording(d, 2, sha = sha(2))
        assertEquals("trigger targets = purge list minus what is never exported", TombstoneTables.PURGED, BackupTables.UNIT_CHILDREN + "speaker_voice" + "correction_guesses" + "diarize_jobs")
        val ins = mapOf(
            "speaker_aliases" to "(recordingId, speaker, alias, origin) VALUES (1, 's', 'a', 'user')",
            "ask_messages" to "(id, recordingId, role, text, createdAtMs) VALUES (50, 1, 'user', 'q', 1)",
            "highlights" to "(id, recordingId, startMs, endMs, text, createdAtMs) VALUES (50, 1, 0, 1, 'h', 1)",
            "summaries" to "(id, recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) VALUES (50, 1, 'builtin:memo', '', '', 'memo', 'DONE', 0, 0, 0, 0, 1, 1)",
            "moments" to "(id, recordingId, tMs, origin, createdAtMs) VALUES (50, 1, 0, 'LIVE', 1)",
            "transcript_edits" to "(recordingId, wordStart, text, updatedAtMs) VALUES (1, 3, 't', 1)",
            "polished_utterances" to "(recordingId, wordStart, text, sourceHash, createdAtMs) VALUES (1, 3, 't', 'h', 1)",
        )
        assertEquals(BackupTables.UNIT_CHILDREN.toSet(), ins.keys)
        for ((t, values) in ins) {
            for (form in listOf("INSERT OR ABORT", "INSERT OR REPLACE", "INSERT OR IGNORE")) {
                d.exec("DELETE FROM `$t` WHERE recordingId = 1")
                clear(d)
                d.exec("$form INTO `$t` $values")
                assertEquals("$form $t", listOf(1L), marks(d))
            }
            // Room's @Update: UPDATE OR ABORT, twice on an already marked recording (would fail with INSERT OR REPLACE inside)
            clear(d)
            repeat(2) { d.exec("UPDATE OR ABORT `$t` SET recordingId = 1 WHERE recordingId = 1") }
            assertEquals("update $t", listOf(1L), marks(d))
            clear(d)
            d.exec("DELETE FROM `$t` WHERE recordingId = 1")
            assertEquals("delete $t", listOf(1L), marks(d))
        }
        // recordings themselves
        clear(d)
        repeat(2) { d.exec("UPDATE OR ABORT recordings SET userNote = 'x' WHERE id = 2") }
        assertEquals(listOf(2L), marks(d))
        // recorder session memo: recordingId NULL → write succeeds, no mark (R-24)
        clear(d)
        d.exec("INSERT OR ABORT INTO moments (id, sessionId, tMs, origin, createdAtMs) VALUES (90, 7, 0, 'LIVE', 1)")
        d.exec("UPDATE OR ABORT moments SET text = 'memo' WHERE id = 90")
        d.exec("DELETE FROM moments WHERE id = 90")
        assertEquals(emptyList<Long>(), marks(d))
        // a finished session hands its memo to the new recording → marked
        d.exec("INSERT INTO moments (id, sessionId, tMs, origin, createdAtMs) VALUES (91, 7, 0, 'LIVE', 1)")
        d.exec("UPDATE moments SET recordingId = 2, sessionId = NULL WHERE sessionId = 7")
        assertEquals(listOf(2L), marks(d))
        // global tables → reserved mark 0
        for (sql in listOf(
            "INSERT INTO summary_templates (name, instructions, createdAtMs, updatedAtMs, icon, sectionsJson, language, includeMindmap, sortOrder) VALUES ('n', 'i', 1, 1, 'x', '[]', '', 1, 0)",
            "INSERT INTO glossary_terms (term, pinned, createdAtMs) VALUES ('t', 0, 1)",
            "INSERT INTO collections (name, sortOrder, createdAtMs) VALUES ('c', 0, 1)",
            "INSERT INTO watch_sources (kind, mode, displayName, recursive, enabled, cutoffMs, cutoffPreset, autoProcess, approvedListOnly, createdAtMs) VALUES ('MEDIASTORE', 'WATCH', 'd', 1, 1, 1, 'NOW', 1, 0, 1)",
            "INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (5, 't', '{}', 1, 1)",
            "INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (5, 5, 'user', 'q', 1)",
            "INSERT OR REPLACE INTO ask_thread_sources (messageId, recordingId, cited) VALUES (5, 1, 0)",
            "INSERT INTO voice_profiles (name, isSelf, createdAtMs, updatedAtMs) VALUES ('v', 0, 1, 1)",
            "INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES ((SELECT id FROM voice_profiles WHERE name = 'v'), 'm', 1, X'00', 'mic', 1, 1)",
        )) {
            clear(d); d.exec(sql)
            assertEquals(sql, listOf(BackupTables.GLOBAL_MARK), marks(d))
        }
        d.close()
    }

    @Test
    fun u15_aChangeDuringARunStaysMarked() {
        val d = BackupTestDb()
        recording(d, 1)
        val snapshot = d.query("SELECT recordingId, atMs FROM backup_dirty").associate { it["recordingId"] as Long to it["atMs"] as Long }
        // the user edits the note while the worker serializes
        d.exec("UPDATE recordings SET userNote = 'later' WHERE id = 1")
        for ((id, at) in snapshot) d.exec("DELETE FROM backup_dirty WHERE recordingId = ? AND atMs = ?", listOf(id, at))
        assertEquals(listOf(1L), marks(d))
        // unchanged since the snapshot → cleared
        val again = d.query("SELECT recordingId, atMs FROM backup_dirty").associate { it["recordingId"] as Long to it["atMs"] as Long }
        for ((id, at) in again) d.exec("DELETE FROM backup_dirty WHERE recordingId = ? AND atMs = ?", listOf(id, at))
        assertEquals(emptyList<Long>(), marks(d))
        d.close()
    }

    @Test
    fun secretInANoteAbortsTheExport() {
        recording(a, 9, sha = sha(9), note = "키는 test-gemini-0001-placeholder 입니다")
        val ex = BackupExporter(a, stage, { null }, listOf("test-gemini-0001-placeholder"), includePhotos = false)
        val r = runCatching { BackupSnapshots.exportAll(ex, emptyMap()) }
        assertTrue(r.exceptionOrNull() is BackupException.SecretLeak)
    }
}
