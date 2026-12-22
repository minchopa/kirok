package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.children
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupRows.with
import io.github.stopthinkingman.kirok.data.backup.BackupRows.without
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupTables
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import io.github.stopthinkingman.kirok.data.backup.UnitObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** M2 backup: correction_guesses never exported, term_suggestions + transcript_edits.origin round-trip, change marks. */
class GuessBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(): BackupTestDb {
        val db = BackupTestDb()
        recording(db, 1)
        children(db, 1)
        db.exec("UPDATE transcript_edits SET origin = 'glossary' WHERE recordingId = 1 AND wordStart = 0")
        db.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, updatedAtMs, origin) VALUES (1, 7, '직접 고침', 1, 'user')")
        db.exec(
            "INSERT INTO correction_guesses (recordingId, wordStart, fromText, toText, nth, source, sourceHash, status, createdAtMs) " +
                "VALUES (1, 0, '벨로나', '벨로라추측', 0, 'glossary', 'h', 'PENDING', 1)",
        )
        db.exec("INSERT INTO term_suggestions (term, misheard, source, count, status, createdAtMs, updatedAtMs) VALUES ('벨로라', '벨로나', 'edit', 2, 'PENDING', 1, 2)")
        db.exec("INSERT INTO term_suggestions (term, misheard, source, count, status, createdAtMs, updatedAtMs) VALUES ('노을빛소리', '빛소리', 'replace', 1, 'REJECTED', 3, 4)")
        return db
    }

    private fun export(db: BackupTestDb): Pair<SnapshotManifest, ObjectStaging> {
        val stage = ObjectStaging(tmp.newFolder())
        val ex = BackupExporter(db, stage, { null }, emptyList(), includePhotos = false, includeVoice = false)
        val (units, globals) = BackupSnapshots.exportAll(ex, emptyMap())
        val m = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32), "test"), 1_700_000_000_000, ByteArray(4))
        return m to stage
    }

    private fun restore(dst: BackupTestDb, m: SnapshotManifest, stage: ObjectStaging) =
        RestoreEngine(dst, { sha -> stage.file(sha).takeIf(File::isFile)?.inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options())

    private fun unit(m: SnapshotManifest, stage: ObjectStaging): UnitObject =
        BackupFormat.json.decodeFromString(UnitObject.serializer(), BackupFormat.gunzip(stage.file(m.units.single().objectSha).inputStream()))

    /** The same snapshot with the unit's transcript_edits rows rewritten (older app / unknown value). */
    private fun withEdits(m: SnapshotManifest, stage: ObjectStaging, f: (kotlinx.serialization.json.JsonObject) -> kotlinx.serialization.json.JsonObject): SnapshotManifest {
        val u = unit(m, stage)
        val next = u.copy(children = u.children + ("transcript_edits" to u.children.getValue("transcript_edits").map(f)))
        val (sha, bytes) = stage.put(BackupFormat.gzip(BackupFormat.json.encodeToString(UnitObject.serializer(), next)))
        return m.copy(units = listOf(m.units.single().copy(objectSha = sha, bytes = bytes)))
    }

    private fun origins(db: BackupTestDb) =
        db.query("SELECT wordStart, origin FROM transcript_edits ORDER BY wordStart").associate { (it["wordStart"] as Number).toInt() to it["origin"] }

    @Test fun guessesAreNeverExportedAndTermSuggestionsRoundTrip() {
        assertFalse("correction_guesses" in BackupTables.UNIT_CHILDREN)
        assertTrue("correction_guesses" in BackupTables.EXCLUDED_TABLES)
        assertTrue("term_suggestions" in BackupTables.GLOBAL)
        val src = source()
        val (m, stage) = export(src)
        val u = unit(m, stage)
        assertFalse("correction_guesses" in u.children.keys)
        assertEquals(setOf("glossary", "user"), u.children.getValue("transcript_edits").map { it["origin"].toString().trim('"') }.toSet())
        val all = m.objectHashes().joinToString("\n") { BackupFormat.gunzip(stage.file(it).inputStream()) }
        assertFalse("a pending guess never appears in any exported object", all.contains("벨로라추측"))
        assertNotNull(m.globals.termSuggestions)
        assertTrue(m.globals.termSuggestions in m.globals.all())
        // the manifest key is the bridge's snake_case slot name
        assertTrue(Json.parseToJsonElement(BackupFormat.json.encodeToString(SnapshotManifest.serializer(), m)).jsonObject["globals"]!!.jsonObject.containsKey("term_suggestions"))

        val dst = BackupTestDb()
        dst.exec("INSERT INTO term_suggestions (term, misheard, source, count, status, createdAtMs, updatedAtMs) VALUES ('벨로라', '벨로나', 'replace', 7, 'ADDED', 9, 9)")
        restore(dst, m, stage)
        assertEquals(mapOf(0 to "glossary", 7 to "user"), origins(dst))
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM correction_guesses"))
        val ts = dst.query("SELECT term, misheard, source, count, status FROM term_suggestions ORDER BY term")
        assertEquals(2, ts.size)
        // (term, misheard) conflict: the local row wins
        assertEquals(listOf<Any?>("벨로라", "벨로나", "replace", 7L, "ADDED"), ts.single { it["term"] == "벨로라" }.values.toList())
        assertEquals(listOf<Any?>("노을빛소리", "빛소리", "replace", 1L, "REJECTED"), ts.single { it["term"] == "노을빛소리" }.values.toList())
        src.close(); dst.close()
    }

    @Test fun missingOrUnknownOriginRestoresAsUser() {
        val src = source()
        val (m, stage) = export(src)
        val old = withEdits(m, stage) { it.without(listOf("origin")) }
        val dst = BackupTestDb()
        restore(dst, old, stage)
        assertEquals(mapOf(0 to "user", 7 to "user"), origins(dst))
        val odd = withEdits(m, stage) { it.with("origin" to "robot") }
        val dst2 = BackupTestDb()
        restore(dst2, odd, stage)
        assertEquals(mapOf(0 to "user", 7 to "user"), origins(dst2))
        src.close(); dst.close(); dst2.close()
    }

    @Test fun olderManifestWithoutTheSlotStillRestores() {
        val src = source()
        val (m, stage) = export(src)
        val noSlot = m.copy(globals = m.globals.copy(termSuggestions = null))
        val dst = BackupTestDb()
        restore(dst, noSlot, stage)
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM term_suggestions"))
        // A reader that predates the slot skips it: the format's JSON ignores unknown keys (FORMAT stays 1).
        assertTrue(BackupFormat.json.configuration.ignoreUnknownKeys)
        assertEquals(1, BackupFormat.FORMAT)
        val text = BackupFormat.json.encodeToString(SnapshotManifest.serializer(), m)
        assertEquals(m.globals.termSuggestions, BackupFormat.json.decodeFromString(SnapshotManifest.serializer(), text).globals.termSuggestions)
        src.close(); dst.close()
    }

    @Test fun changeMarksTermSuggestionsGlobalGuessesNothing() {
        val db = BackupTestDb()
        recording(db, 1)
        db.exec("DELETE FROM backup_dirty")
        db.exec(
            "INSERT INTO correction_guesses (recordingId, wordStart, fromText, toText, source, sourceHash, createdAtMs) VALUES (1, 0, '벨로나', '벨로라', 'glossary', 'h', 1)",
        )
        db.exec("UPDATE correction_guesses SET status = 'REJECTED'")
        db.exec("DELETE FROM correction_guesses")
        assertEquals("guess writes leave no backup mark", 0L, db.count("SELECT COUNT(*) FROM backup_dirty"))
        db.exec("INSERT INTO term_suggestions (term, misheard, source, createdAtMs, updatedAtMs) VALUES ('벨로라', '벨로나', 'edit', 1, 1)")
        assertEquals(listOf(BackupTables.GLOBAL_MARK), db.query("SELECT recordingId FROM backup_dirty").map { (it["recordingId"] as Number).toLong() })
        db.exec("DELETE FROM backup_dirty")
        db.exec("UPDATE term_suggestions SET count = 2")
        assertEquals(1L, db.count("SELECT COUNT(*) FROM backup_dirty WHERE recordingId = 0"))
        assertEquals(0L, db.count("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND tbl_name = 'correction_guesses'"))
        db.close()
    }
}
