package io.github.stopthinkingman.kirok

import androidx.work.ExistingWorkPolicy
import io.github.stopthinkingman.kirok.data.backup.RestoredAudio
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.imports.ImportCommitter
import io.github.stopthinkingman.kirok.data.imports.ImportItem
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** U-15 (debounce half; the "changed during a run stays marked" half is in [BackupDbTest]). */
class BackupScheduleTest {
    /** WorkManager's unique-work rule for one name: KEEP leaves a pending request alone, REPLACE swaps it. */
    private class UniqueQueue {
        val enqueued = mutableListOf<WorkScheduler.BackupSpec>()
        var pending: WorkScheduler.BackupSpec? = null
        fun enqueue(spec: WorkScheduler.BackupSpec) {
            if (pending != null && spec.policy == ExistingWorkPolicy.KEEP) return
            pending = spec; enqueued += spec
        }
    }

    @Test
    fun tenAutomaticEnqueuesMakeOneDelayedWork() {
        val q = UniqueQueue()
        repeat(10) { q.enqueue(WorkScheduler.backupSpec(manual = false)) }
        assertEquals(1, q.enqueued.size)
        assertEquals(WorkScheduler.BACKUP, q.pending!!.name)
        assertEquals(2 * 60 * 1000L, q.pending!!.delayMs)
        assertEquals(ExistingWorkPolicy.KEEP, q.pending!!.policy)
        // "지금 백업" never waits behind a pending automatic run
        q.enqueue(WorkScheduler.backupSpec(manual = true))
        assertEquals(2, q.enqueued.size)
        assertEquals(0L, q.pending!!.delayMs)
        // an edit right after does not push the manual run away
        q.enqueue(WorkScheduler.backupSpec(manual = false))
        assertEquals(0L, q.pending!!.delayMs)
        // the running backup re-arms itself under another name (a KEEP on its own name would be dropped)
        assertTrue(WorkScheduler.BACKUP_FOLLOWUP != WorkScheduler.BACKUP)
    }

    /** M3: Google Drive debounce (KEEP + 10 min), manual REPLACE, minimum auto interval, restore cancellation. */
    @Test
    fun driveDebounceIntervalAndRestoreCancel() {
        val auto = WorkScheduler.gdriveBackupSpec(manual = false)
        assertEquals(WorkScheduler.GDRIVE_BACKUP, auto.name)
        assertEquals(ExistingWorkPolicy.KEEP, auto.policy)
        assertEquals(10 * 60 * 1000L, auto.delayMs)
        val manual = WorkScheduler.gdriveBackupSpec(manual = true)
        assertEquals(WorkScheduler.GDRIVE_BACKUP, manual.name)
        assertEquals(ExistingWorkPolicy.REPLACE, manual.policy)
        assertEquals(0L, manual.delayMs)
        assertTrue(WorkScheduler.GDRIVE_FOLLOWUP != WorkScheduler.GDRIVE_BACKUP)

        val now = 1_000_000_000_000L
        assertTrue("manual is never rate limited", io.github.stopthinkingman.kirok.worker.DriveBackupPolicy.autoAllowed(true, now - 60_000, now, true))
        assertTrue("never succeeded runs at once", io.github.stopthinkingman.kirok.worker.DriveBackupPolicy.autoAllowed(false, 0L, now, true))
        assertFalse("within an hour with dirty text is held", io.github.stopthinkingman.kirok.worker.DriveBackupPolicy.autoAllowed(false, now - 30 * 60_000, now, true))
        assertTrue("only audio left bypasses the interval", io.github.stopthinkingman.kirok.worker.DriveBackupPolicy.autoAllowed(false, now - 30 * 60_000, now, false))
        assertTrue("after an hour runs", io.github.stopthinkingman.kirok.worker.DriveBackupPolicy.autoAllowed(false, now - 60 * 60_000, now, true))

        assertTrue(WorkScheduler.GDRIVE_BACKUP in WorkScheduler.RESTORE_CANCEL_WORKS)
        assertTrue(WorkScheduler.GDRIVE_FOLLOWUP in WorkScheduler.RESTORE_CANCEL_WORKS)
    }
}

/** U-5 / B4 / B5: a restored row is connected only to a file whose bytes are that audio; it never becomes runnable. */
class RestoredAudioTest {
    private val sha = "a".repeat(64)
    private fun row(uri: String = RestoredAudio.placeholder(sha), state: RecordingState = RecordingState.SKIPPED) = RecordingEntity(
        id = 7, mediaUri = uri, displayName = "Voice 7.m4a", source = RecordingSource.VOICE, sizeBytes = 1007, durationMs = 60_000,
        dateAddedSec = 1, audioSha256 = sha, state = state,
    )

    @Test
    fun relinkNeedsTheSameBytes() {
        var repointed: String? = null
        val repoint = { _: Long, u: String -> repointed = u; true }
        assertFalse(RestoredAudio.relink(row(), "content://media/external/audio/media/9", { "b".repeat(64) }, repoint))
        assertFalse(RestoredAudio.relink(row(), "content://media/external/audio/media/9", { null }, repoint))
        assertFalse(RestoredAudio.relink(row(uri = "content://media/external/audio/media/1"), "content://media/external/audio/media/9", { sha }, repoint))
        assertFalse(RestoredAudio.relink(row().copy(audioSha256 = null), "content://media/external/audio/media/9", { sha }, repoint))
        assertEquals(null, repointed)
        assertTrue(RestoredAudio.relink(row(), "content://media/external/audio/media/9", { sha }, repoint))
        assertEquals("content://media/external/audio/media/9", repointed)
    }

    @Test
    fun placeholderScheme() {
        assertTrue(RestoredAudio.isPlaceholder(row()))
    }

    private class Port(val rows: MutableMap<Long, RecordingEntity>, val hashOf: (String) -> String) : ImportCommitter.Port {
        var inserts = 0; var enqueues = 0; var transitions = 0; var dropped = 0
        override suspend fun findByUri(uri: String) = rows.values.firstOrNull { it.mediaUri == uri }
        override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity? = null
        override suspend fun findBySha(sha: String) = rows.values.firstOrNull { it.audioSha256 == sha }
        override fun takePermission(uri: String) = Unit
        override fun hash(uri: String) = hashOf(uri)
        override suspend fun insert(e: RecordingEntity): Long { inserts++; return -1 }
        override suspend fun transition(id: Long, to: RecordingState, reason: String?) { transitions++ }
        override fun enqueueTranscribe() { enqueues++ }
        override fun dropCopy(key: String) { dropped++ }
        override suspend fun repoint(id: Long, key: String): Boolean { rows[id] = rows.getValue(id).copy(mediaUri = key); return true }
        override suspend fun revive(e: RecordingEntity): Long = error("no revive")
    }

    private fun item(uri: String) = ImportItem(uri, "Voice 7.m4a", "audio/mp4", 1007, 60_000, sha, isCopy = false)

    @Test
    fun importOfTheSameAudioConnectsAPlaceholderWithoutQueueing() = runTest {
        val p = Port(mutableMapOf(7L to row())) { sha }
        val id = ImportCommitter(p).commit(item("content://com.example.docs/document/1"), queue = true, template = null)
        assertEquals(7L, id)
        assertEquals("content://com.example.docs/document/1", p.rows.getValue(7).mediaUri)
        assertEquals(0, p.inserts); assertEquals(0, p.enqueues); assertEquals(0, p.transitions)
    }

    @Test
    fun aDifferentFileIsNotConnected() = runTest {
        // The staged SHA says it matches, but the file read now is different: nothing changes.
        val p = Port(mutableMapOf(7L to row())) { "c".repeat(64) }
        ImportCommitter(p).commit(item("content://com.example.docs/document/2"), queue = true, template = null)
        assertTrue(RestoredAudio.isPlaceholder(p.rows.getValue(7)))
        assertEquals(0, p.enqueues); assertEquals(0, p.transitions)
    }

    @Test
    fun aSettingChangeLeavesTheGlobalMark() {
        val db = BackupTestDb()
        io.github.stopthinkingman.kirok.data.backup.BackupTables.markGlobal(db)
        io.github.stopthinkingman.kirok.data.backup.BackupTables.markGlobal(db)
        val rows = db.query("SELECT recordingId FROM backup_dirty")
        assertEquals(listOf(0L), rows.map { (it["recordingId"] as Number).toLong() })
        db.close()
    }
}
