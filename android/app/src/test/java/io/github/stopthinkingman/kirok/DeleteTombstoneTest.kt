package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.awaitsManualProcessing
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.data.repo.TombstoneStore
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import io.github.stopthinkingman.kirok.data.repo.claimUpload
import io.github.stopthinkingman.kirok.data.repo.sweepSends
import io.github.stopthinkingman.kirok.network.stt.SendHead
import io.github.stopthinkingman.kirok.network.stt.SendStore
import io.github.stopthinkingman.kirok.network.stt.SplitAudio
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.worker.DetectionFilter
import io.github.stopthinkingman.kirok.worker.verifyTemplates
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.ui.folders.FolderCostGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteTombstoneTest {

    /** In-memory stand-in for the Room tables the delete flow touches. */
    private class FakeStore : TombstoneStore {
        val rows = linkedMapOf<Long, RecordingEntity>()
        val children = mutableMapOf<Long, Int>()
        val reservations = mutableSetOf<Long>()
        val released = mutableListOf<Long>()

        override suspend fun <T> tx(block: suspend () -> T): T = block()
        override suspend fun hasActiveUri(uri: String) = visible().any { it.mediaUri == uri }
        override suspend fun getRaw(id: Long) = rows[id]
        override suspend fun put(e: RecordingEntity) { rows[e.id] = e }
        var onTombstones: () -> Unit = {}
        override suspend fun tombstones() = onTombstones().let { rows.values.filter { it.deletedAtMs != null } }
        override suspend fun deleteChildren(recordingId: Long) { children.remove(recordingId) }
        override suspend fun releaseBudget(recordingId: Long) { released += recordingId; reservations.remove(recordingId) }

        // What the DAO exposes: lists hide tombstones, de-duplication lookups do not.
        fun visible() = rows.values.filter { it.deletedAtMs == null }
        fun findByUri(uri: String) = rows.values.firstOrNull { it.mediaUri == uri }
        fun findBySha(sha: String) = rows.values.firstOrNull { it.audioSha256 == sha }
    }

    private fun rec(id: Long, state: RecordingState, remote: String? = null) = RecordingEntity(
        id = id, mediaUri = "content://media/external/audio/media/$id", displayName = "음성 $id.m4a",
        source = RecordingSource.VOICE, sizeBytes = 1000, durationMs = 60_000, dateAddedSec = 1_700_000_100,
        audioSha256 = "sha$id", state = state, title = "회의 $id", counterpart = "김팀장",
        transcriptText = "본문", transcriptJson = "{}", summaryJson = "{}", summaryText = "요약", summaryFirstLine = "요약",
        todoCount = 2, starred = true, starredAtMs = 5, userNote = "메모", titleEdited = true, tags = "업무",
        interactionId = null, remoteFileName = remote, bridgeJobId = "job",
    )

    @Test fun deleteAndClaimInBothOrders() = runBlocking {
        for (deleteFirst in listOf(true, false)) {
            val store = FakeStore()
            store.rows[1] = rec(1, RecordingState.QUEUED).copy(transcriptText = null)
            val delete = RecordingDeleter(store)
            val costs = BudgetLedgerTest.FakeStore()
            val ledger = BudgetLedger(costs)
            ledger.confirm(1, "prior", 60000, 123, now)
            if (deleteFirst) {
                delete.purge(delete.softDelete(listOf(1)).deleted)
                assertNull(store.claimUpload(1, ledger, 100000, now))
            } else {
                assertNotNull(store.claimUpload(1, ledger, 100000, now))
                assertNotNull(costs.openReservation(1))
                assertEquals(listOf(1L), delete.softDelete(listOf(1)).blockedInProgress)
                ledger.confirm(1, "new", 60000, 3200, now)
                assertNotNull(costs.byInteraction("new"))
            }
            assertNull(costs.openReservation(1))
            assertEquals(123L, costs.byInteraction("prior")!!.costMicros)
        }
    }

    @Test fun purgeProtectsActiveGrant() = runBlocking {
        val store = FakeStore()
        val delete = RecordingDeleter(store)
        val row = rec(1, RecordingState.DONE).copy(mediaUri = "content://docs/a")
        store.rows[1] = row
        delete.softDelete(listOf(1))
        val uri = delete.purge(listOf(1)).single().mediaUri
        store.rows[2] = row.copy(id = 2)
        var releases = 0
        delete.releaseIfUnused(uri) { releases++ }
        assertEquals(0, releases)
        store.rows.remove(2)
        delete.releaseIfUnused(uri) { releases++ }
        assertEquals(1, releases)
    }

    @Test fun folderRecheckedBeforeCharge() {
        // v3: the upload gate re-evaluates against the current watch_sources (was: DataStore folder lists).
        val row = rec(1, RecordingState.QUEUED).copy(relativePath = "Audio/Sub/", mediaUri = "content://media/external/audio/media/1")
        val audio = io.github.stopthinkingman.kirok.data.db.WatchSourceEntity(
            id = 1, kind = "MEDIASTORE", relativePath = "Audio/", displayName = "Audio", cutoffMs = 0,
        )
        val sub = audio.copy(id = 2, relativePath = "Audio/Sub/", mode = "EXCLUDE")
        assertTrue(DetectionFilter.mayUpload(row, listOf(audio), migrated = true, installMs = 0))
        assertFalse(DetectionFilter.mayUpload(row, listOf(audio, sub), migrated = true, installMs = 0))
        assertFalse(DetectionFilter.mayUpload(row, listOf(audio.copy(cutoffMs = now + 1000)), migrated = true, installMs = 0))
        assertTrue(DetectionFilter.mayUpload(row.copy(autoEligible = false), listOf(audio, sub), migrated = true, installMs = 0))
    }

    @Test fun cancelledFolderChangeHasNoSideEffects() {
        val gate = FolderCostGate()
        var writes = 0
        gate.request(true) { writes++ }
        gate.finish(false)
        gate.finish(true)
        assertEquals(0, writes)
        gate.request(true) { writes++ }
        gate.finish(true)
        assertEquals(1, writes)
    }

    @Test fun staleCapabilitiesCannotAuthorizeNewTemplates() = runBlocking {
        val caps = BridgeCapabilities(templates = listOf("brief", "interview"))
        val s = AppSettings(bridgeUrl = "https://a", bridgeToken = "a", bridgeCapabilities = caps,
            defaultTemplate = RecordingType.BRIEF)
        assertFalse(s.sameBridge(s.copy(bridgeUrl = "https://b")))
        assertFalse(s.sameBridge(s.copy(bridgeToken = "b")))
        for (type in listOf(RecordingType.INTERVIEW, RecordingType.BRIEF)) {
            assertNull(verifyTemplates(s, type) { BridgeCapabilities.LEGACY })
            assertNotNull(verifyTemplates(s, type) { caps })
        }
        val checked = verifyTemplates(s, RecordingType.AUTO) { BridgeCapabilities.LEGACY }
        assertFalse(checked!!.bridgeCapabilities.supportsTemplate("brief"))
    }

    private val now = 2_000_000_000_000L

    @Test
    fun deleteThenScanNeverRedetectsOrBills() = runBlocking {
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE); children[1] = 3 }
        val d = RecordingDeleter(store) { now }
        val r = d.softDelete(listOf(1))
        assertEquals(listOf(1L), r.deleted)
        assertTrue(store.visible().isEmpty())
        d.purge(r.deleted)

        // The next scan sees the same MediaStore file (and copies of it): both lookups still hit the tombstone,
        // so nothing is inserted / queued / billed again.
        assertNotNull(store.findByUri("content://media/external/audio/media/1"))
        assertNotNull(store.findBySha("sha1"))
        assertTrue(store.visible().isEmpty())
        assertEquals(1, store.rows.size)
    }

    @Test
    fun purgeKeepsOnlyBookkeepingFields() = runBlocking {
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE, remote = "files/abc"); children[1] = 3 }
        val d = RecordingDeleter(store) { now }
        d.softDelete(listOf(1))
        val p = d.purge(listOf(1)).single()
        assertEquals(now, p.deletedAtMs)
        assertEquals(RecordingState.SKIPPED, p.state)
        assertFalse(p.autoEligible)
        assertEquals(RecordingDeleter.PURGED_REASON, p.stateReason)
        listOf(p.transcriptText, p.transcriptJson, p.summaryJson, p.summaryText, p.summaryFirstLine, p.title,
            p.counterpart, p.userNote, p.interactionId, p.bridgeJobId, p.tags).forEach { assertNull(it) }
        assertEquals(0, p.todoCount)
        assertFalse(p.starred)
        // kept
        assertEquals("content://media/external/audio/media/1", p.mediaUri)
        assertEquals("sha1", p.audioSha256)
        assertEquals("음성 1.m4a", p.displayName)
        assertEquals(60_000, p.durationMs)
        assertEquals("files/abc", p.remoteFileName)
        assertNull(store.children[1]) // aliases / ask / highlights gone
        assertTrue(1L in store.released) // unconditional: a racing reservation can never leak
    }

    @Test
    fun purgedTombstoneUploadIsSweptAsOrphan() = runBlocking {
        val store = FakeStore().apply {
            rows[1] = rec(1, RecordingState.QUEUED, remote = "files/stale").copy(transcriptText = null)
            rows[2] = rec(2, RecordingState.QUEUED, remote = "files/resume").copy(transcriptText = null, interactionId = "i")
        }
        val d = RecordingDeleter(store) { now }
        d.softDelete(listOf(1, 2))
        // In the trash nothing processes it: an upload with nothing to resume goes now, not in thirty days.
        assertEquals(listOf(1L), TranscribeQueue.orphanedRemoteFiles(store.rows.values.toList()).map { it.id })
        d.purge(listOf(1))
        assertEquals(listOf(1L), TranscribeQueue.orphanedRemoteFiles(store.rows.values.toList()).map { it.id })
    }

    @Test
    fun deletionReleasesOpenReservations() = runBlocking {
        val store = FakeStore().apply {
            rows[1] = rec(1, RecordingState.QUEUED); rows[2] = rec(2, RecordingState.RETRYING); rows[3] = rec(3, RecordingState.DONE)
            reservations += listOf(1L, 2L)
        }
        RecordingDeleter(store) { now }.softDelete(listOf(1, 2, 3))
        assertTrue(store.reservations.isEmpty())
        assertEquals(listOf(1L, 2L, 3L), store.released)
    }

    @Test
    fun inProgressItemsAreNotDeleted() = runBlocking {
        val store = FakeStore().apply {
            rows[1] = rec(1, RecordingState.UPLOADING); rows[2] = rec(2, RecordingState.TRANSCRIBING)
            rows[3] = rec(3, RecordingState.SUMMARIZING); rows[4] = rec(4, RecordingState.NEEDS_ACTION)
        }
        val r = RecordingDeleter(store) { now }.softDelete(listOf(1, 2, 3, 4))
        assertEquals(listOf(4L), r.deleted)
        assertEquals(listOf(1L, 2L, 3L), r.blockedInProgress)
        assertEquals(3, store.visible().size)
    }

    @Test
    fun undoRestoresUntouchedRowBeforePurge() = runBlocking {
        val original = rec(1, RecordingState.DONE)
        val store = FakeStore().apply { rows[1] = original }
        val d = RecordingDeleter(store) { now }
        d.softDelete(listOf(1))
        val back = d.undo(listOf(1)).single()
        assertNull(back.deletedAtMs)
        assertEquals(original.transcriptText, back.transcriptText)
        assertEquals(original.state, back.state)
        assertTrue(d.purge(listOf(1)).isEmpty()) // nothing pending any more
        // after a purge, undo is no longer possible
        d.softDelete(listOf(1)); d.purge(listOf(1))
        assertTrue(d.undo(listOf(1)).isEmpty())
    }

    @Test
    fun theTrashKeepsEverythingForThirtyDays() = runBlocking {
        var clock = now
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE); rows[2] = rec(2, RecordingState.DONE); children[1] = 3 }
        val d = RecordingDeleter(store) { clock }
        d.softDelete(listOf(1))
        clock = now + RecordingDeleter.KEEP_MS - 1
        assertTrue(d.purgeExpired().isEmpty())
        assertEquals("본문", store.rows[1]!!.transcriptText)
        assertEquals(3, store.children[1])
        // Restored on the last day, as it was.
        assertEquals(rec(1, RecordingState.DONE).copy(updatedAtMs = clock), d.undo(listOf(1)).single().copy(createdAtMs = rec(1, RecordingState.DONE).createdAtMs))
        // Deleted anew: thirty days from now on.
        d.softDelete(listOf(1))
        clock += RecordingDeleter.KEEP_MS - 1
        assertTrue(d.purgeExpired().isEmpty())
        clock += 1
        assertEquals(listOf(1L), d.purgeExpired().map { it.id })
        assertNull(store.rows[1]!!.transcriptText)
        assertNull(store.children[1])
        assertTrue("idempotent", d.purgeExpired().isEmpty())
        assertTrue("gone for good", d.undo(listOf(1)).isEmpty())
        assertNull(store.rows[2]!!.deletedAtMs)
    }

    @Test
    fun aClockSetBackDeletesNothing() = runBlocking {
        var clock = now
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE) }
        val d = RecordingDeleter(store) { clock }
        d.softDelete(listOf(1))
        clock = 0
        assertTrue(d.purgeExpired().isEmpty())
        assertEquals("본문", store.rows[1]!!.transcriptText)
    }

    /** Restored and deleted again between the look at the trash and the wipe: its thirty days start anew. */
    @Test
    fun whatIsRestoredWhileTheTrashIsEmptiedStays() = runBlocking {
        var clock = now
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE); rows[2] = rec(2, RecordingState.DONE) }
        val d = RecordingDeleter(store) { clock }
        d.softDelete(listOf(1, 2))
        clock += RecordingDeleter.KEEP_MS
        val listed = store.rows.values.filter { it.deletedAtMs != null }.map { it.id }
        assertEquals(listOf(1L, 2L), listed)
        val racing = object : TombstoneStore by store {
            override suspend fun tombstones() = store.tombstones().map { (it as RecordingEntity).copy() }.also {
                store.rows[1] = store.rows[1]!!.copy(deletedAtMs = null)
                store.rows[2] = store.rows[2]!!.copy(deletedAtMs = clock)
            }
        }
        assertTrue(RecordingDeleter(racing) { clock }.purgeExpired().isEmpty())
        assertEquals("본문" to "본문", store.rows[1]!!.transcriptText to store.rows[2]!!.transcriptText)
    }

    @Test
    fun daysLeftCountsWholeDays() {
        val day = 86_400_000L
        assertEquals(30, RecordingDeleter.daysLeft(now, now))
        assertEquals(30, RecordingDeleter.daysLeft(now, now + day - 1))
        assertEquals(29, RecordingDeleter.daysLeft(now, now + day))
        assertEquals(1, RecordingDeleter.daysLeft(now, now + RecordingDeleter.KEEP_MS - 1))
        assertEquals(0, RecordingDeleter.daysLeft(now, now + RecordingDeleter.KEEP_MS))
        assertEquals("a clock set back", 30, RecordingDeleter.daysLeft(now, now - 10 * day))
    }

    /** "영구 삭제한 녹음 다시 표시" does not empty the trash. */
    @Test
    fun showingThePermanentlyDeletedAgainLeavesTheTrash() = runBlocking {
        val store = FakeStore().apply { (1L..2L).forEach { rows[it] = rec(it, RecordingState.DONE) } }
        val d = RecordingDeleter(store) { now }
        d.softDelete(listOf(1, 2))
        d.purge(listOf(1))
        assertEquals(listOf(1L), d.reviveAll().map { it.id })
        assertNotNull(store.rows[2]!!.deletedAtMs)
        assertEquals("본문", store.rows[2]!!.transcriptText)
    }

    @Test
    fun reviveShowsAsUnprocessedWithoutAutoBilling() = runBlocking {
        val store = FakeStore().apply { rows[1] = rec(1, RecordingState.DONE) }
        val d = RecordingDeleter(store) { now }
        d.softDelete(listOf(1)); d.purge(listOf(1))
        val r = d.reviveAll().single()
        assertNull(r.deletedAtMs)
        assertEquals(RecordingState.SKIPPED, r.state) // "미처리": only a manual "처리하기" queues it
        assertFalse(r.autoEligible)
        assertEquals(1, store.rows.size) // the row is never removed
        assertEquals(listOf(r), store.visible())
        assertTrue(r.awaitsManualProcessing)
    }

    @Test
    fun purgeDropsTheJobButRestoringKeepsIt() = runBlocking {
        val store = FakeStore()
        val dropped = mutableListOf<String>()
        val delete = RecordingDeleter(store, dropJob = { ref ->
            // Dropped only once the wipe is written.
            assertTrue(store.rows.values.none { it.interactionId == ref })
            dropped += ref
        })
        for (id in 1L..3L) store.rows[id] = rec(id, RecordingState.RETRYING).copy(transcriptText = null, interactionId = "dev:job$id")
        store.rows[4] = rec(4, RecordingState.DONE)
        delete.softDelete(listOf(1, 2, 3, 4))
        assertTrue(dropped.isEmpty())
        delete.undo(listOf(1))
        assertEquals("dev:job1", store.rows[1]!!.interactionId)
        delete.purge(listOf(1, 2, 4))
        assertEquals(listOf("dev:job2"), dropped)
        delete.revive(listOf(3))
        assertEquals("restored from the trash, not wiped", listOf("dev:job2"), dropped)
        assertEquals("dev:job3", store.rows[3]!!.interactionId)
    }

    /** The wipe is saved first. Killed before the files went, the next start finds them. */
    @Test
    fun whatADeletedRecordingHasSentGoesAtTheNextStart() = runBlocking {
        val home = java.nio.file.Files.createTempDirectory("sends").toFile()
        try {
            val sends = SendStore(java.io.File(home, SendStore.DIR))
            val pieces = SplitAudio(home, { _, _ -> error("no") }, { _, _ -> error("no") })
            val store = FakeStore()
            val names = listOf("purged", "revived", "undoable", "waiting", "transcribed", "gone")
            for ((i, name) in names.withIndex()) {
                val id = i + 1L
                if (name != "gone") store.rows[id] = rec(id, RecordingState.NEEDS_ACTION).copy(transcriptText = "본문".takeIf { name == "transcribed" })
                sends.start(id, SendHead(bytes = 1, durationMs = 1, model = "m", terms = listOf("키록")))
                java.io.File(home, SplitAudio.DIR).apply { mkdirs() }.resolve("$id-0.ogg").writeText("x")
            }
            val killed = RecordingDeleter(store, dropFiles = { throw IllegalStateException("killed here") }) { now }
            killed.softDelete(listOf(1, 2, 3))
            killed.purge(listOf(1, 2)); killed.revive(listOf(2))
            assertEquals("all still there", 6, sends.ids().size)
            sweepSends(sends.ids() + pieces.ids(), store::getRaw) { sends.delete(it); pieces.delete(it) }
            assertEquals(setOf(3L, 4L), sends.ids())
            assertEquals(setOf(3L, 4L), pieces.ids())
            assertEquals("undone, it goes on from there", listOf(3L), killed.undo(listOf(3)).map { it.id })
        } finally { home.deleteRecursively() }
    }
}
