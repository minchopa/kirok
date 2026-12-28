package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.BackupSamples.sha
import io.github.stopthinkingman.kirok.data.ask.CrossAnswerJson
import io.github.stopthinkingman.kirok.data.ask.CrossScope
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupRows
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.IdRemap
import io.github.stopthinkingman.kirok.data.backup.ObjectSource
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.RestoreMerger
import io.github.stopthinkingman.kirok.data.backup.RestoreMerger.Action
import io.github.stopthinkingman.kirok.data.backup.RestoreNormalizer
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.data.summaries.AutoRules
import io.github.stopthinkingman.kirok.worker.IngestEngine
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private fun rec(
    id: Long = 1, state: RecordingState = RecordingState.DONE, transcript: String? = "t", deleted: Long? = null,
    sha: String? = sha(id.toInt()), interaction: String? = null, uri: String = "content://media/external/audio/media/$id",
) = RecordingEntity(
    id = id, mediaUri = uri, displayName = "a$id.m4a", relativePath = "Recordings/Voice Recorder/", source = RecordingSource.VOICE,
    sizeBytes = 100 + id, durationMs = 60_000, dateAddedSec = 1_700_000_000, audioSha256 = sha, state = state,
    transcriptText = transcript, deletedAtMs = deleted, interactionId = interaction, volume = "external_primary",
    remoteFileName = interaction?.let { "files/x" }, bridgeJobId = "job", attempts = 4, autoEligible = true,
)

/** U-3 / U-4 / U-5 / U-9. */
class RestoreNormalizerTest {
    private val ph = RestoredAudio.placeholder(sha(1))

    @Test
    fun b2_everyStateRow() {
        assertEquals(RecordingState.DONE, RestoreNormalizer.recording(rec(state = RecordingState.DONE), ph).state)
        for (s in listOf(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING, RecordingState.SUMMARIZING, RecordingState.RETRYING, RecordingState.NEEDS_ACTION)) {
            val n = RestoreNormalizer.recording(rec(state = s), ph)
            assertEquals(s.name, RecordingState.NEEDS_ACTION, n.state)
            assertEquals(RestoreNormalizer.SUMMARY_AGAIN, n.stateReason)
        }
        for (s in RecordingState.entries) {
            val n = RestoreNormalizer.recording(rec(state = s, transcript = null), ph)
            assertEquals(RecordingState.SKIPPED, n.state); assertFalse(n.autoEligible)
            assertEquals(RestoreNormalizer.UNPROCESSED, n.stateReason)
        }
        val n = RestoreNormalizer.recording(rec(state = RecordingState.TRANSCRIBING, interaction = "int-9"), ph)
        assertNull(n.interactionId); assertNull(n.remoteFileName); assertNull(n.bridgeJobId); assertEquals(0, n.attempts)
        assertEquals(rec().costMicros, n.costMicros)
    }

    @Test
    fun b6_tombstoneComesBackUnchangedAndPurged() {
        val tomb = RecordingDeleter.purged(rec(deleted = 5), 9).copy(remoteFileName = null, bridgeJobId = null, attempts = 0, autoEligible = false)
        val out = RestoreNormalizer.recording(tomb, ph)
        assertEquals(tomb.copy(mediaUri = ph), out)
        assertTrue(RecordingDeleter.isPurged(out))
        // R-4: a tampered tombstone (content + queue state + wrong reason) is decided by deletedAtMs and re-purged
        val forged = rec(deleted = 5, state = RecordingState.QUEUED).copy(stateReason = "x", userNote = "내용", autoEligible = true)
        val f = RestoreNormalizer.recording(forged, ph)
        assertTrue(RecordingDeleter.isPurged(f)); assertNull(f.userNote); assertNull(f.transcriptText); assertFalse(f.autoEligible)
    }

    @Test
    fun u4_nothingRestoredIsPickedByAWorker() {
        for (s in RecordingState.entries) for (t in listOf("t", null)) for (d in listOf(null, 5L)) {
            val n = RestoreNormalizer.recording(rec(state = s, transcript = t, deleted = d, interaction = "i"), ph)
            assertFalse("$s/$t/$d runnable", TranscribeQueue.isRunnable(n))
            assertFalse("$s picked by summaries", n.state in setOf(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING))
            assertFalse(n.autoEligible)
        }
        for (st in listOf(SummaryEntity.STATE_PENDING, SummaryEntity.STATE_RUNNING, SummaryEntity.STATE_DONE, SummaryEntity.STATE_FAILED)) {
            for (result in listOf("{}", null)) {
                val o = RestoreNormalizer.summary(JsonObject(mapOf("state" to JsonPrimitive(st), "resultJson" to (result?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull))))
                val out = (o["state"] as JsonPrimitive).content
                assertTrue(out != SummaryEntity.STATE_PENDING && out != SummaryEntity.STATE_RUNNING)
                assertEquals(if (result != null) SummaryEntity.STATE_DONE else SummaryEntity.STATE_FAILED, out)
            }
        }
    }

    @Test
    fun u5_mediaStoreUriOnlyAfterShaVerification() {
        val row = RestoreNormalizer.recording(rec(), ph)
        assertTrue(RestoredAudio.isPlaceholder(row.mediaUri))
        val candidate = "content://media/external/audio/media/77"
        var pointed: String? = null
        val repoint = { _: Long, u: String -> pointed = u; true }
        assertFalse(RestoredAudio.relink(row, candidate, { sha(2) }, repoint)) // different file
        assertFalse(RestoredAudio.relink(row, candidate, { null }, repoint)) // unreadable
        assertFalse(RestoredAudio.relink(row.copy(audioSha256 = null), candidate, { sha(1) }, repoint)) // legacy: never
        assertNull(pointed)
        assertTrue(RestoredAudio.relink(row, candidate, { sha(1) }, repoint))
        assertEquals(candidate, pointed)
    }

    @Test
    fun u9_restoredFoldersCannotOpenAutomaticProcessing() {
        val now = 1_765_000_000_000
        val src = WatchSourceEntity(id = 3, kind = WatchSourceEntity.KIND_MEDIASTORE, volume = "external_primary", relativePath = "Recordings/Call/",
            displayName = "통화", cutoffMs = 1, cutoffPreset = WatchSourceEntity.PRESET_INSTALL, cutoffConfirmedAtMs = 2,
            approvedUrisJson = "[\"content://media/external/audio/media/1\"]", approvedListOnly = true, lastScanMs = 5, lastError = "e")
        val out = RestoreNormalizer.source(src, now)!!
        assertTrue(out.cutoffMs >= now); assertNull(out.cutoffConfirmedAtMs); assertNull(out.approvedUrisJson)
        assertFalse(out.approvedListOnly); assertNull(out.lastScanMs); assertEquals(WatchSourceEntity.PRESET_NOW, out.cutoffPreset)
        assertNull(RestoreNormalizer.source(src.copy(kind = WatchSourceEntity.KIND_SAF, treeUri = "content://x/tree/1"), now))
    }
}

/** U-6 / U-7 (merge table) on the real engine. */
class RestoreMergerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun theEightCellsAndRevive() {
        val live = rec(); val noText = rec(transcript = null, state = RecordingState.QUEUED); val tomb = rec(deleted = 1)
        fun d(b: RecordingEntity, bTomb: Boolean, l: RecordingEntity?, revive: Boolean = false) = RestoreMerger.decide(b, bTomb, l, revive)
        assertEquals(Action.INSERT, d(live, false, null))
        assertEquals(Action.INSERT_TOMBSTONE, d(tomb, true, null))
        assertEquals(Action.SKIP_EXISTS, d(live, false, live))
        assertEquals(Action.SKIP_EXISTS, d(tomb, true, live))
        assertEquals(Action.FILL, d(live, false, noText))
        assertEquals(Action.SKIP_EXISTS, d(noText, false, noText)) // backup has no transcript either
        assertEquals(Action.SKIP_IN_FLIGHT, d(live, false, noText.copy(interactionId = "int")))
        assertEquals(Action.SKIP_EXISTS, d(tomb, true, noText))
        assertEquals(Action.SKIP_DELETED, d(live, false, tomb))
        assertEquals(Action.SKIP_DELETED, d(tomb, true, tomb))
        assertEquals(Action.REVIVE, d(live, false, tomb, revive = true))
        assertEquals(Action.SKIP_DELETED, d(tomb, true, tomb, revive = true))
    }

    private fun backupOf(db: BackupTestDb, stage: ObjectStaging): SnapshotManifest {
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(db, stage, { null }, emptyList(), false), null)
        return BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
    }

    @Test
    fun fillKeepsTheLocalFileLinkAndReleasesTheReservation() {
        val src = BackupTestDb(); val dst = BackupTestDb()
        recording(src, 1, note = "백업 메모"); BackupSamples.children(src, 1)
        recording(src, 2)
        // local: #1 queued without transcript and a reservation; #2 deleted locally
        recording(dst, 10, sha = sha(1), state = "QUEUED", transcript = null, uri = "content://media/external/audio/media/500")
        dst.exec("INSERT INTO cost_ledger (recordingId, monthKey, audioMs, costMicros, createdAtMs) VALUES (10, '2026-12', 1, 3200, 1)")
        recording(dst, 11, sha = sha(2), deleted = 3, state = "SKIPPED", reason = "삭제됨", transcript = null)
        val stage = ObjectStaging(tmp.newFolder())
        val m = backupOf(src, stage)
        val r = RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options())
        assertEquals(1, r.filled); assertEquals(1, r.skippedDeleted)
        val row = dst.query("SELECT * FROM recordings WHERE id = 10").single()
        assertEquals("content://media/external/audio/media/500", row["mediaUri"])
        assertEquals("백업 메모", row["userNote"]); assertEquals("DONE", row["state"])
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM cost_ledger WHERE interactionId IS NULL"))
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM highlights WHERE recordingId = 10"))
        assertEquals(null, dst.query("SELECT deletedAtMs FROM recordings WHERE id = 11").single().values.single().let { if (it == null) null else "kept" }?.let { null })
        assertEquals(3L, dst.query("SELECT deletedAtMs FROM recordings WHERE id = 11").single()["deletedAtMs"])
        // with the revive option the locally deleted one comes back with its content (local URI kept)
        val r2 = RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options(reviveDeleted = true))
        assertEquals(1, r2.filled)
        val back = dst.query("SELECT * FROM recordings WHERE id = 11").single()
        assertNull(back["deletedAtMs"]); assertEquals("DONE", back["state"]); assertEquals("content://media/external/audio/media/11", back["mediaUri"])
        src.close(); dst.close()
    }

    /** Deleted on the web less than 30 days ago: what is here is newer than the backup. */
    @Test
    fun aDeletedRecordingThatStillHasItsContentsOnlyComesBack() {
        val src = BackupTestDb(); val dst = BackupTestDb()
        recording(src, 1, note = "옛 메모"); BackupSamples.children(src, 1)
        recording(dst, 7, sha = sha(1), deleted = 3, note = "새 메모"); BackupSamples.children(dst, 7)
        val stage = ObjectStaging(tmp.newFolder())
        val m = backupOf(src, stage)
        fun restore(revive: Boolean) = RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options(reviveDeleted = revive))
        assertEquals(1, restore(false).skippedDeleted)
        assertEquals(3L, dst.query("SELECT deletedAtMs FROM recordings").single()["deletedAtMs"])
        assertEquals(1, restore(true).filled)
        val row = dst.query("SELECT * FROM recordings").single()
        assertNull(row["deletedAtMs"]); assertEquals("새 메모", row["userNote"])
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM highlights WHERE recordingId = 7"))
        src.close(); dst.close()
    }

    /** U-7: insert refused by DbGuards (-1) → children never attached to another recording. */
    @Test
    fun refusedInsertNeverAttachesChildrenElsewhere() {
        val src = BackupTestDb(); val dst = BackupTestDb()
        recording(src, 1); BackupSamples.children(src, 1)
        recording(dst, 1, sha = sha(99)) // occupies id 1, different audio
        val stage = ObjectStaging(tmp.newFolder())
        val m = backupOf(src, stage)
        // A port whose recordings insert answers -1 (the DbGuards RAISE(IGNORE) path) even though the key lookup missed.
        val refusing = object : io.github.stopthinkingman.kirok.data.backup.BackupSql by dst {
            override fun insert(table: String, values: Map<String, Any?>): Long = if (table == "recordings") -1 else dst.insert(table, values)
        }
        val r = RestoreEngine(refusing, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options())
        assertEquals(0, r.inserted)
        for (t in io.github.stopthinkingman.kirok.data.db.TombstoneTables.PURGED) assertEquals(t, 0L, dst.count("SELECT COUNT(*) FROM `$t`"))
        src.close(); dst.close()
    }
}

/** U-8: every remapped reference points at the new ids when every id collides. */
class IdRemapTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun allReferencesFollowTheNewIds() {
        val src = BackupTestDb(); val dst = BackupTestDb()
        src.exec("INSERT INTO summary_templates (id, name, icon, instructions, sectionsJson, language, includeMindmap, sortOrder, createdAtMs, updatedAtMs) VALUES (1, '견적', 'notes', '견적', '[]', '', 1, 0, 1, 1)")
        src.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (1, '거래처', 0, 1)")
        src.exec("INSERT INTO watch_sources (id, kind, mode, volume, relativePath, displayName, recursive, enabled, cutoffMs, cutoffPreset, autoProcess, defaultTemplateKey, extraTemplateKeys, defaultCollectionId, approvedListOnly, createdAtMs) VALUES (1, 'MEDIASTORE', 'WATCH', 'external_primary', 'Recordings/Call/', '통화', 1, 1, 1, 'NOW', 1, 'custom:1', ?, 1, 0, 1)",
            listOf(AutoRules.encode(listOf("custom:1", "builtin:memo"), 2, null, 7)))
        recording(src, 1, collectionId = 1, sourceId = 1)
        src.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs, resultJson) VALUES (1, 'custom:1', '견적', 'h', 'custom', 'DONE', 0, 0, 0, 1, 1, 1, '{}')")
        src.exec("INSERT INTO moments (recordingId, tMs, photoPath, origin, createdAtMs) VALUES (1, 0, '1/p.jpg', 'LIVE', 1)")
        src.exec("INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (1, 'q', ?, 1, 1)", listOf(Json.encodeToString(CrossScope.serializer(), CrossScope(kind = CrossScope.SELECTED, collectionId = 1, ids = listOf(1)))))
        src.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (1, 1, 'user', 'q', 1)")
        src.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, citationsJson, createdAtMs) VALUES (2, 1, 'assistant', 'a', '{\"citations\":[{\"recordingId\":1,\"title\":\"t\"}]}', 1)")
        src.exec("INSERT INTO ask_thread_sources (messageId, recordingId, cited) VALUES (2, 1, 1)")
        // destination: every id already taken by something else
        dst.exec("INSERT INTO summary_templates (id, name, icon, instructions, sectionsJson, language, includeMindmap, sortOrder, createdAtMs, updatedAtMs) VALUES (1, '다른', 'notes', '다른', '[]', '', 1, 0, 1, 1)")
        dst.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (1, '다른', 0, 1)")
        dst.exec("INSERT INTO watch_sources (id, kind, mode, volume, relativePath, displayName, recursive, enabled, cutoffMs, cutoffPreset, autoProcess, approvedListOnly, createdAtMs) VALUES (1, 'MEDIASTORE', 'WATCH', 'external_primary', 'Recordings/Voice Recorder/', '음성', 1, 1, 1, 'NOW', 1, 0, 1)")
        recording(dst, 1, sha = sha(50))
        dst.exec("INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (1, 'x', '{}', 1, 1)")
        dst.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (1, 1, 'user', 'x', 1)")
        dst.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (2, 1, 'assistant', 'x', 1)")
        val stage = ObjectStaging(tmp.newFolder()); val photos = tmp.newFolder()
        File(photos, "1").mkdirs()
        File(photos, "1/p.jpg").writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(src, stage, { File(photos, it) }, emptyList(), true), null)
        val m = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        val r = RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options())
        val newRec = r.remap.recordings.getValue(1); val newTpl = r.remap.templates.getValue(1)
        val newCol = r.remap.collections.getValue(1); val newSrc = r.remap.sources.getValue(1)
        assertTrue(newRec != 1L && newTpl != 1L && newCol != 1L && newSrc != 1L)
        val row = dst.query("SELECT collectionId, sourceId FROM recordings WHERE id = ?", listOf(newRec)).single()
        assertEquals(newCol, row["collectionId"]); assertEquals(newSrc, row["sourceId"])
        assertEquals("custom:$newTpl", dst.query("SELECT templateKey FROM summaries WHERE recordingId = ?", listOf(newRec)).single()["templateKey"])
        val s = dst.query("SELECT * FROM watch_sources WHERE id = ?", listOf(newSrc)).single()
        assertEquals("custom:$newTpl", s["defaultTemplateKey"]); assertEquals(newCol, s["defaultCollectionId"])
        assertEquals(listOf("custom:$newTpl", "builtin:memo"), AutoRules.decode(s["extraTemplateKeys"] as String)!!.keys)
        assertEquals(7L, AutoRules.decode(s["extraTemplateKeys"] as String)!!.sinceMs)
        val scope = Json.decodeFromString(CrossScope.serializer(), dst.query("SELECT scopeJson FROM ask_threads WHERE title = 'q'").single()["scopeJson"] as String)
        assertEquals(listOf(newRec), scope.ids); assertEquals(newCol, scope.collectionId)
        val cit = dst.query("SELECT citationsJson FROM ask_thread_messages WHERE role = 'assistant' AND text = 'a'").single()["citationsJson"] as String
        assertEquals(newRec, Json { ignoreUnknownKeys = true }.decodeFromString(CrossAnswerJson.serializer(), cit).citations.single().recordingId)
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM ask_thread_sources WHERE recordingId = ?", newRec))
        assertTrue((dst.query("SELECT photoPath FROM moments WHERE recordingId = ?", listOf(newRec)).single()["photoPath"] as String).startsWith("$newRec/"))
        // global auto rule (DataStore) uses the same remap
        assertEquals(listOf("custom:$newTpl"), AutoRules.decode(r.remap.autoRule(AutoRules.encode(listOf("custom:1"), 1, null, 1)))!!.keys)
        assertNull(r.remap.autoRule(AutoRules.encode(listOf("custom:99"), 1, null, 1)))
        src.close(); dst.close()
    }
}

/** U-10 / I-3: a restored DB keeps every existing de-duplication line of the detector intact. */
class RestoreIngestTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun restored(): FakeIngestPort = runBlocking {
        val src = BackupTestDb(); val dst = BackupTestDb()
        recording(src, 1, sha = "sha:content://media/external/audio/media/1", name = "Voice 1.m4a")
        recording(src, 2, sha = "sha:tomb", deleted = 5, state = "SKIPPED", reason = "삭제됨", transcript = null, name = "Del.m4a")
        val stage = ObjectStaging(tmp.newFolder())
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(src, stage, { null }, emptyList(), false), null)
        val m = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        RestoreEngine(dst, { stage.file(it).inputStream() }, tmp.newFolder()).apply(m, RestoreEngine.Options())
        val port = FakeIngestPort(listOf(IngestSamples.source(1, "Recordings/Voice Recorder/", cutoff = IngestSamples.INSTALL)), IngestSamples.settings)
        dst.query("SELECT * FROM recordings").forEach { r -> val e = BackupRows.recording(BackupRows.toJson(r)); port.rows[e.id] = e }
        port.nextId = port.rows.keys.max() + 1
        src.close(); dst.close()
        port
    }

    @Test
    fun u10_sameShaSameLocationOrTombstoneShaQueueNothing() = runBlocking {
        val port = restored()
        val probe = FakeProbe()
        val after = IngestSamples.INSTALL + 60_000
        // same SHA at another place
        val sameSha = IngestSamples.ms(1, "Copy.m4a", "Recordings/Voice Recorder/", after)
        // same location (name + size + folder) as restored row #1: no hash call at all
        val sameLoc = IngestSamples.ms(1, "Voice 1.m4a", "Recordings/Voice Recorder/", after).copy(uri = "content://media/external_primary/audio/media/900", sizeBytes = 1001)
        // tombstone SHA
        probe.shaOf = { if (it.endsWith("/901")) "sha:tomb" else "sha:$it" }
        val tombCopy = IngestSamples.ms(901, "Del copy.m4a", "Recordings/Voice Recorder/", after)
        val now = IngestSamples.INSTALL + 120_000
        val r = IngestEngine(port, probe, java.time.ZoneOffset.UTC).run(listOf(sameLoc), now)
        assertEquals(0, port.inserts); assertTrue("no hash for a location match", probe.hashed.isEmpty())
        val r2 = IngestEngine(port, probe, java.time.ZoneOffset.UTC).run(listOf(sameSha, tombCopy), now)
        assertEquals(0, port.inserts)
        assertTrue(port.rows.values.none { TranscribeQueue.isRunnable(it) })
        assertEquals(0, r.queued + r2.queued)
    }

    @Test
    fun i3_oldFilesNotInTheBackupStayHeldByTheCutoff() = runBlocking {
        val port = restored()
        val probe = FakeProbe()
        // the new device's install time is "now"; an old recording copied over (content time before it) is new to the DB
        val old = IngestSamples.ms(77, "Voice 777.m4a", "Recordings/Voice Recorder/", IngestSamples.INSTALL + 60_000, modifiedMs = IngestSamples.INSTALL - 86_400_000)
        val r = IngestEngine(port, probe, java.time.ZoneOffset.UTC).run(listOf(old), IngestSamples.INSTALL + 120_000)
        assertEquals(0, r.queued)
        assertTrue(port.rows.values.none { TranscribeQueue.isRunnable(it) })
    }
}
