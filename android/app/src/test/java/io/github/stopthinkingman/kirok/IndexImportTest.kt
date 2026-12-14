package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.imports.ImportCommitter
import io.github.stopthinkingman.kirok.data.imports.ImportItem
import io.github.stopthinkingman.kirok.data.imports.ImportRules
import io.github.stopthinkingman.kirok.data.index.AudioIndex
import io.github.stopthinkingman.kirok.data.index.AudioKind
import io.github.stopthinkingman.kirok.data.index.IndexFilter
import io.github.stopthinkingman.kirok.data.index.IndexImport
import io.github.stopthinkingman.kirok.data.index.IndexPeriod
import io.github.stopthinkingman.kirok.data.index.IndexedAudio
import io.github.stopthinkingman.kirok.data.index.KnownIndex
import io.github.stopthinkingman.kirok.data.index.RawAudio
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v3.1 §2.7–2.8: N1–N5 and N7 over fake ports (call counts observable). */
class IndexImportTest {
    private val now = 1_765_000_000_000L

    /** One in-memory DB behind both ports, counting every write and hash. */
    private class FakeDb : IndexImport.Port, ImportCommitter.Port {
        val rows = linkedMapOf<Long, RecordingEntity>()
        var inserts = 0; var hashes = 0; var transitions = 0; var enqueues = 0; var revives = 0
        var shaOf: (String) -> String? = { "sha:$it" }
        var durationOf: (String) -> Long = { 0 }
        private var next = 1L
        override fun durationMs(uri: String) = durationOf(uri)
        override fun hash(uri: String): String { hashes++; return shaOf(uri) ?: error("unreadable") }
        override suspend fun findByUri(uri: String) = rows.values.firstOrNull { it.mediaUri == uri }
        override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
            rows.values.firstOrNull { it.relativePath == relativePath && it.displayName == displayName && it.sizeBytes == sizeBytes && (it.volume ?: "external_primary") == volume }
        override suspend fun findBySha(sha: String) = rows.values.firstOrNull { it.audioSha256 == sha }
        override fun takePermission(uri: String) = Unit
        override suspend fun insert(e: RecordingEntity): Long {
            // DbGuards trigger: one live row per SHA.
            if (rows.values.any { it.audioSha256 == e.audioSha256 && it.deletedAtMs == null }) return -1
            inserts++; val id = next++; rows[id] = e.copy(id = id); return id
        }
        override suspend fun transition(id: Long, to: RecordingState, reason: String?) {
            transitions++; rows[id] = rows.getValue(id).copy(state = to, stateReason = reason)
        }
        override fun enqueueTranscribe() { enqueues++ }
        override fun dropCopy(key: String) = Unit
        var repointOk = true
        override suspend fun repoint(id: Long, key: String): Boolean {
            // Unique mediaUri index: another row already at [key] makes the update fail, as does a failing DB.
            if (!repointOk || rows.values.any { it.mediaUri == key && it.id != id }) return false
            rows[id] = rows.getValue(id).copy(mediaUri = key); return true
        }
        override suspend fun revive(e: RecordingEntity): Long {
            revives++; rows[e.id] = e.copy(deletedAtMs = null, state = RecordingState.QUEUED, autoEligible = false); return e.id
        }
    }

    /** IndexImport.Port that counts hashes as nullable (stage side). */
    private class StagePort(val db: FakeDb) : IndexImport.Port {
        override fun durationMs(uri: String) = db.durationMs(uri)
        override fun hash(uri: String): String? { db.hashes++; return db.shaOf(uri) }
        override suspend fun findByUri(uri: String) = db.findByUri(uri)
        override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
            db.findByLocation(volume, relativePath, displayName, sizeBytes)
        override suspend fun findBySha(sha: String) = db.findBySha(sha)
    }

    private fun audio(id: Long, name: String = "음성 00$id.m4a", path: String = "Recordings/Voice Recorder/", durationMs: Long = 60_000) =
        IndexedAudio("content://media/external/audio/media/$id", name, path, "external_primary", "audio/mp4", 1000L + id, durationMs,
            now - 1000, null, null, AudioKind.VOICE)

    private suspend fun commitAll(db: FakeDb, items: List<ImportItem>, queue: Boolean) =
        items.map { ImportCommitter(db).commit(it, queue, if (queue) RecordingType.AUTO else null, now) }

    @Test fun n1IndexFilterAndSelectionWriteNothing() = runTest {
        val db = FakeDb()
        val raws = (1L..5L).map { RawAudio("content://media/external/audio/media/$it", "음성 00$it.m4a", "Recordings/Voice Recorder/", "external_primary", "audio/mp4", 10, 60_000, now / 1000, now / 1000, isRecording = true) }
        val list = AudioIndex.build(raws, KnownIndex(emptyList()), emptyList(), emptyList())
        val (main, _) = IndexFilter(period = IndexPeriod.ALL).apply(list, now)
        val selected = AudioIndex.selectAll(main)
        assertEquals(5, selected.size)
        assertEquals(0, db.inserts); assertEquals(0, db.hashes); assertEquals(0, db.transitions); assertEquals(0, db.enqueues)
        assertTrue(db.rows.isEmpty())
    }

    @Test fun n2ListOnlyIsSkippedNeverAutoAndFree() = runTest {
        val db = FakeDb()
        val st = IndexImport.stage(listOf(audio(1), audio(2)), StagePort(db))
        assertEquals(2, db.hashes) // list-only needs the SHA too (trigger + tombstones)
        commitAll(db, IndexImport.listOnly(st.batch), queue = false)
        assertEquals(2, db.rows.size)
        db.rows.values.forEach {
            assertEquals(RecordingState.SKIPPED, it.state)
            assertEquals(ImportCommitter.LIST_ONLY_REASON, it.stateReason)
            assertFalse(it.autoEligible)
        }
        assertEquals(0, db.enqueues)
    }

    @Test fun n2StartQueuesOnlyAfterTheConfirmationAndStaysExplicit() = runTest {
        val db = FakeDb()
        val st = IndexImport.stage(listOf(audio(1)), StagePort(db))
        assertTrue(db.rows.isEmpty()) // staging alone inserts nothing
        val c = IndexImport.confirm(st.batch, emptySet(), spentMicros = 0, budgetMicros = 10_000_000, geminiConfigured = true, bulkAck = false)
        assertTrue(c.canStart)
        assertEquals(60_000L, c.totalMs)
        commitAll(db, IndexImport.toStart(st.batch, emptySet()), queue = true)
        val row = db.rows.values.single()
        assertEquals(RecordingState.QUEUED, row.state)
        assertFalse(row.autoEligible)
        assertEquals(1, db.enqueues)
    }

    @Test fun n3SameShaTwiceInOneSelectionIsOneRow() = runTest {
        val db = FakeDb()
        db.shaOf = { "same" }
        val st = IndexImport.stage(listOf(audio(1), audio(2, name = "copy.m4a")), StagePort(db))
        assertEquals(1, st.batch.items.size)
        assertEquals(1, st.duplicatesInSelection)
        commitAll(db, IndexImport.toStart(st.batch, emptySet()), queue = true)
        assertEquals(1, db.rows.size)
    }

    @Test fun n3UriThenLocationThenShaThenTrigger() = runTest {
        val db = FakeDb()
        // Same file already in the list under the same URI → live duplicate, nothing new.
        commitAll(db, IndexImport.toStart(IndexImport.stage(listOf(audio(1)), StagePort(db)).batch, emptySet()), queue = true)
        val again = IndexImport.stage(listOf(audio(1)), StagePort(db)).batch
        assertEquals(1L, again.items.single().existingId)
        assertTrue(IndexImport.toStart(again, emptySet()).isEmpty())
        // Same location, other URI (e.g. seen through SAF before) → matched before hashing decides.
        val moved = audio(1).copy(uri = "content://media/external/audio/media/99")
        assertEquals(1L, IndexImport.stage(listOf(moved), StagePort(db)).batch.items.single().existingId)
        // Same content elsewhere → SHA match.
        db.shaOf = { "sha:content://media/external/audio/media/1" }
        val copy = audio(7, name = "elsewhere.m4a", path = "Music/")
        assertEquals(1L, IndexImport.stage(listOf(copy), StagePort(db)).batch.items.single().existingId)
        // Committed without a staged SHA (hash at commit time): the SHA lookup returns the existing row, no second row.
        // (The DB trigger itself, for a race past every lookup, is covered by RedTeamP1Test.)
        val racing = ImportItem("content://media/external/audio/media/8", "r.m4a", "audio/mp4", 1, 60_000, "sha:content://media/external/audio/media/1", false)
        assertEquals(1L, ImportCommitter(db).commit(racing.copy(sha256 = null), queue = true, template = null, nowMs = now))
        assertEquals(1, db.rows.size)
    }

    @Test fun n4TombstoneOnlyComesBackWhenTicked() = runTest {
        val db = FakeDb()
        commitAll(db, IndexImport.listOnly(IndexImport.stage(listOf(audio(1)), StagePort(db)).batch), queue = false)
        db.rows[1] = db.rows.getValue(1).copy(deletedAtMs = now)
        val batch = IndexImport.stage(listOf(audio(1)), StagePort(db)).batch
        val item = batch.items.single()
        assertTrue(item.existingDeleted)
        assertEquals(false, item.reviveApproved)
        // Select-all never takes it; list-only skips it; start without the tick skips it.
        assertTrue(IndexImport.listOnly(batch).isEmpty())
        assertTrue(IndexImport.toStart(batch, emptySet()).isEmpty())
        // Even if an unticked item reached importItem with queue=true, it is not revived.
        ImportCommitter(db).commit(item, queue = true, template = null, nowMs = now)
        assertEquals(0, db.revives)
        assertTrue(db.rows.getValue(1).deletedAtMs != null)
        // Ticked on the sheet → revived.
        val ticked = IndexImport.toStart(batch, setOf(1L))
        assertEquals(true, ticked.single().reviveApproved)
        commitAll(db, ticked, queue = true)
        assertEquals(1, db.revives)
        assertNull(db.rows.getValue(1).deletedAtMs)
        // Legacy share/picker items (reviveApproved = null) keep the v3 rule.
        assertTrue(ImportCommitter.mayRevive(item.copy(reviveApproved = null), queue = true))
        assertFalse(ImportCommitter.mayRevive(item.copy(reviveApproved = null), queue = false))
    }

    @Test fun redTeamP1RevivingAPlaceNowHoldingAnotherTranscribedAudioChargesNothing() = runTest {
        val db = FakeDb()
        val uriA = "content://media/external/audio/media/1"
        // A: deleted recording at uriA (sha-A). B: another recording, already transcribed (sha-B).
        db.rows[1] = RecordingEntity(id = 1, mediaUri = uriA, displayName = "a.m4a", source = RecordingSource.VOICE, sizeBytes = 1,
            durationMs = 60_000, dateAddedSec = 1, audioSha256 = "sha-A", state = RecordingState.SKIPPED, deletedAtMs = now)
        db.rows[2] = RecordingEntity(id = 2, mediaUri = "content://media/external/audio/media/2", displayName = "b.m4a",
            source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 60_000, dateAddedSec = 1, audioSha256 = "sha-B", state = RecordingState.DONE)
        // The file now at uriA holds B's audio.
        db.shaOf = { if (it == uriA) "sha-B" else "sha:$it" }

        // Index: shown as the existing B, not as a revivable tombstone.
        val batch = IndexImport.stage(listOf(audio(1, name = "a.m4a", path = "Other/")), StagePort(db)).batch
        assertEquals(2L, batch.items.single().existingId)
        assertFalse(batch.items.single().existingDeleted)
        assertTrue(IndexImport.toStart(batch, setOf(1L, 2L)).isEmpty())

        // Even a ticked revive of A that reaches the committer (with or without a staged SHA) is refused.
        val forced = ImportItem(uriA, "a.m4a", "audio/mp4", 1, 60_000, "sha-B", false, existingId = 1, existingDeleted = true, reviveApproved = true)
        assertEquals(2L, ImportCommitter(db).commit(forced, queue = true, template = null, nowMs = now))
        assertEquals(2L, ImportCommitter(db).commit(forced.copy(sha256 = null), queue = true, template = null, nowMs = now))
        assertEquals(0, db.revives); assertEquals(0, db.enqueues); assertEquals(0, db.inserts)
        assertTrue(db.rows.getValue(1).deletedAtMs != null)
        assertEquals(RecordingState.DONE, db.rows.getValue(2).state)

        // Unreadable file at the place: never revived either.
        db.shaOf = { null }
        ImportCommitter(db).commit(forced.copy(sha256 = null), queue = true, template = null, nowMs = now)
        assertEquals(0, db.revives)
        // Same audio still there → revive allowed (the legitimate case keeps working).
        db.shaOf = { "sha-A" }
        ImportCommitter(db).commit(forced.copy(sha256 = null), queue = true, template = null, nowMs = now)
        assertEquals(1, db.revives)
    }

    // ---- Red-team 2/3 P1: the file actually uploaded is the one verified, right before the revive.

    private val uriA = "content://media/external/audio/media/1"
    private val uriB = "content://media/external/audio/media/2"

    private val rowB = RecordingEntity(id = 2, mediaUri = uriB, displayName = "b.m4a", source = RecordingSource.VOICE, sizeBytes = 1,
        durationMs = 60_000, dateAddedSec = 1, audioSha256 = "sha-B", state = RecordingState.DONE)

    /** Tombstone A (id 1, sha-A at [uriA]) and B (id 2, sha-B at [uriB], already transcribed). */
    private fun dbWithTombstoneAndB() = FakeDb().apply {
        rows[1] = RecordingEntity(id = 1, mediaUri = uriA, displayName = "a.m4a", source = RecordingSource.VOICE, sizeBytes = 1001,
            durationMs = 60_000, dateAddedSec = 1, audioSha256 = "sha-A", state = RecordingState.SKIPPED, deletedAtMs = now)
        rows[2] = rowB
        shaOf = { if (it == uriA) "sha-A" else "sha:$it" }
    }

    private fun assertNothingRevivedAndBKept(db: FakeDb) {
        assertEquals(0, db.revives); assertEquals(0, db.enqueues); assertEquals(0, db.inserts)
        assertTrue(db.rows.getValue(1).deletedAtMs != null)
        assertEquals(uriA, db.rows.getValue(1).mediaUri)
        assertEquals(RecordingState.SKIPPED, db.rows.getValue(1).state)
        assertEquals(rowB, db.rows.getValue(2)) // existing B row untouched
    }

    /** Stage A's place as a ticked tombstone revive (SHA computed while the confirmation screen opens). */
    private suspend fun stagedRevive(db: FakeDb): ImportItem {
        val batch = IndexImport.stage(listOf(audio(1, name = "a.m4a", path = "Other/")), StagePort(db)).batch
        val item = batch.items.single()
        assertEquals(1L, item.existingId); assertTrue(item.existingDeleted); assertEquals("sha-A", item.sha256)
        return IndexImport.toStart(batch, setOf(1L)).single().also { assertEquals(true, it.reviveApproved) }
    }

    @Test fun redTeam2P1FileReplacedWhileConfirmScreenOpenRevivesNothing() = runTest {
        for (replacement in listOf("sha-B", "sha-C")) { // B = already transcribed audio, C = audio we never saw
            val db = dbWithTombstoneAndB()
            val ticked = stagedRevive(db)
            db.shaOf = { if (it == uriA) replacement else "sha:$it" } // A's file swapped for another after staging
            ImportCommitter(db).commit(ticked, queue = true, template = RecordingType.AUTO, nowMs = now)
            assertNothingRevivedAndBKept(db)
        }
    }

    @Test fun redTeam2P1UnreadableFileAtStartRevivesNothing() = runTest {
        val db = dbWithTombstoneAndB()
        val ticked = stagedRevive(db)
        db.shaOf = { null } // read fails right before the revive
        ImportCommitter(db).commit(ticked, queue = true, template = RecordingType.AUTO, nowMs = now)
        assertNothingRevivedAndBKept(db)
        // Unchanged file: the staged revive still works (legitimate case).
        db.shaOf = { if (it == uriA) "sha-A" else "sha:$it" }
        ImportCommitter(db).commit(ticked, queue = true, template = RecordingType.AUTO, nowMs = now)
        assertEquals(1, db.revives); assertNull(db.rows.getValue(1).deletedAtMs); assertEquals(uriA, db.rows.getValue(1).mediaUri)
    }

    /** Single import (picker): a copy of A elsewhere is chosen while A's old place now holds B. */
    private fun singlePick(uri: String) =
        ImportItem(uri, "a copy.m4a", "audio/mp4", 1, 60_000, sha256 = null, isCopy = false, reviveApproved = true)

    @Test fun redTeam2P1SingleImportRevivesAtTheVerifiedChosenUriOnly() = runTest {
        val db = dbWithTombstoneAndB()
        val copy = "content://com.android.externalstorage.documents/document/primary%3ACopy%2Fa.m4a"
        db.shaOf = { when (it) { uriA -> "sha-B"; copy -> "sha-A"; else -> "sha:$it" } }
        assertEquals(1L, ImportCommitter(db).commit(singlePick(copy), queue = true, template = null, nowMs = now))
        assertEquals(1, db.revives)
        val revived = db.rows.getValue(1)
        assertNull(revived.deletedAtMs)
        assertEquals(copy, revived.mediaUri) // the queued row uploads the file the user picked, never the old uriA
        assertEquals(0, db.inserts); assertEquals(RecordingState.DONE, db.rows.getValue(2).state)
    }

    @Test fun redTeam2P1SingleImportRepointFailureRevivesNothing() = runTest {
        val copy = "content://com.android.externalstorage.documents/document/primary%3ACopy%2Fa.m4a"
        // (a) the DB update fails
        val db = dbWithTombstoneAndB()
        db.shaOf = { when (it) { uriA -> "sha-B"; copy -> "sha-A"; else -> "sha:$it" } }
        db.repointOk = false
        assertEquals(1L, ImportCommitter(db).commit(singlePick(copy), queue = true, template = null, nowMs = now))
        assertNothingRevivedAndBKept(db)
        // (b) the chosen file changes between the SHA lookup and the revive check (read twice → second read differs)
        val db2 = dbWithTombstoneAndB()
        var reads = 0
        db2.shaOf = { if (it == copy) (if (reads++ == 0) "sha-A" else "sha-B") else "sha:$it" }
        ImportCommitter(db2).commit(singlePick(copy), queue = true, template = null, nowMs = now)
        assertNothingRevivedAndBKept(db2)
        // (c) the chosen file can no longer be read at the revive
        val db3 = dbWithTombstoneAndB()
        var reads3 = 0
        db3.shaOf = { if (it == copy) (if (reads3++ == 0) "sha-A" else null) else "sha:$it" }
        ImportCommitter(db3).commit(singlePick(copy), queue = true, template = null, nowMs = now)
        assertNothingRevivedAndBKept(db3)
    }

    @Test fun redTeamP1ContentCheckRules() {
        fun rec(id: Long, sha: String?) = RecordingEntity(id = id, mediaUri = "u$id", displayName = "d", source = RecordingSource.VOICE,
            sizeBytes = 1, durationMs = 1, dateAddedSec = 1, audioSha256 = sha, state = RecordingState.SKIPPED, deletedAtMs = 1)
        assertTrue(ImportCommitter.contentStillDeleted(rec(1, "x"), "x", rec(1, "x")))
        assertFalse(ImportCommitter.contentStillDeleted(rec(1, "x"), "y", null))
        assertFalse(ImportCommitter.contentStillDeleted(rec(1, "x"), null, null))
        // Legacy tombstone without a SHA: only when no other row holds the current audio.
        assertTrue(ImportCommitter.contentStillDeleted(rec(1, null), "y", null))
        assertFalse(ImportCommitter.contentStillDeleted(rec(1, null), "y", rec(2, "y")))
    }

    @Test fun n5UnknownLengthIsReReadThenExcluded() = runTest {
        val db = FakeDb()
        db.durationOf = { if (it.endsWith("/2")) 42_000 else 0 }
        val st = IndexImport.stage(listOf(audio(1, durationMs = 0), audio(2, durationMs = 0)), StagePort(db))
        assertEquals(listOf(42_000L), st.batch.items.map { it.durationMs })
        assertEquals(ImportRules.Reject.NO_DURATION, st.batch.rejected.single().second)
        assertEquals("길이를 읽을 수 없음", ImportRules.Reject.NO_DURATION.ko)
        // The excluded one was never hashed.
        assertEquals(1, db.hashes)
    }

    @Test fun pathAndTimesReachTheRow() = runTest {
        val db = FakeDb()
        val call = audio(3, name = "meeting.m4a", path = "Recordings/Call/").copy(nameTimeMs = 123L)
        commitAll(db, IndexImport.toStart(IndexImport.stage(listOf(call), StagePort(db)).batch, emptySet()), queue = true)
        val row = db.rows.values.single()
        assertEquals(RecordingSource.CALL, row.source) // folder-based call detection (needs the path)
        assertEquals("Recordings/Call/", row.relativePath)
        assertEquals("external_primary", row.volume)
        assertEquals((now - 1000) / 1000, row.dateAddedSec) // the file's DATE_ADDED, not the import time
        assertEquals(123L, row.recordedAtMs)
        // Without the new fields (share/picker) the row is built as before.
        val legacy = ImportCommitter.newRow(ImportItem("u", "meeting.m4a", "audio/mp4", 1, 1, "s", true), "u", "s", null, now)
        assertEquals(RecordingSource.IMPORTED, legacy.source)
        assertEquals(now / 1000, legacy.dateAddedSec)
    }

    @Test fun n7OverBudgetCannotStartButListOnlyStillWorks() {
        val items = (1..3).map { ImportItem("u$it", "n$it", "audio/mp4", 1, 60 * 60_000L, "s$it", false) }
        val batch = ImportBatch(items, emptyList())
        // 3 h ≈ $0.576 at the default price.
        val ok = IndexImport.confirm(batch, emptySet(), spentMicros = 0, budgetMicros = 1_000_000, geminiConfigured = true, bulkAck = false)
        assertTrue(ok.canStart)
        assertEquals(1_000_000L, ok.remainingMicros)
        val over = IndexImport.confirm(batch, emptySet(), spentMicros = 600_000, budgetMicros = 1_000_000, geminiConfigured = true, bulkAck = false)
        assertFalse(over.canStart)
        assertTrue(over.blockReason!!.contains("남은 예산"))
        assertEquals(3, IndexImport.listOnly(batch).size)
        val noKey = IndexImport.confirm(batch, emptySet(), 0, 10_000_000, geminiConfigured = false, bulkAck = false)
        assertFalse(noKey.canStart)
        assertEquals("설정에서 API 키를 입력해 주세요", noKey.blockReason)
    }

    @Test fun i5NeedsAnExtraTickInsteadOfBlocking() {
        val items = (1..11).map { ImportItem("u$it", "n$it", "audio/mp4", 1, 60_000, "s$it", false) }
        val batch = ImportBatch(items, emptyList())
        val c = IndexImport.confirm(batch, emptySet(), 0, 100_000_000, true, bulkAck = false)
        assertTrue(c.needsBulkAck)
        assertFalse(c.canStart)
        assertTrue(IndexImport.confirm(batch, emptySet(), 0, 100_000_000, true, bulkAck = true).canStart)
        assertFalse(IndexImport.confirm(ImportBatch(items.take(10), emptyList()), emptySet(), 0, 100_000_000, true, false).needsBulkAck)
    }

    @Test fun selectionAboveTwoHundredIsCut() = runTest {
        val db = FakeDb()
        val st = IndexImport.stage((1L..201L).map { audio(it) }, StagePort(db))
        assertEquals(200, st.batch.items.size)
        assertEquals(ImportRules.Reject.TOO_MANY, st.batch.rejected.single().second)
    }

    @Test fun cancelStopsThePreparationWithoutWrites() = runTest {
        val db = FakeDb()
        var n = 0
        val st = IndexImport.stage((1L..5L).map { audio(it) }, StagePort(db), cancelled = { n++ >= 2 })
        assertTrue(st.cancelled)
        assertEquals(2, st.batch.items.size)
        assertEquals(0, db.inserts)
        assertEquals("37개 담음 · 이미 있는 3개 제외", IndexImport.listOnlyMessage(37, 3))
    }
}
