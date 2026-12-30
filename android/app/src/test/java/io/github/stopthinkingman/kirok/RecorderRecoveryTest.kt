package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.recorder.FinalizeFlow
import io.github.stopthinkingman.kirok.recorder.RecorderRecovery
import io.github.stopthinkingman.kirok.recorder.RecorderStopFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A recording that could not be saved is tried again while the process lives on (P1-B). */
class RecorderRecoveryTest {
    /** One session over several passes: the part, the MediaStore item and the row stay as the pass before left them. */
    private class Session(val id: Long = 1) : FinalizeFlow.Steps {
        var muxFails = false
        var publishFails = false
        var done = false
        var partDeleted = false
        var rows = 0
        var created = 0
        override var pendingUri: String? = null
        override suspend fun existingRow(uri: String) = if (rows > 0) FinalizeFlow.Existing(5, 1000, detected = true) else null
        override fun partExists() = !partDeleted
        override fun mux(): Long = if (muxFails) throw IllegalStateException("MediaMuxer.stop failed") else 100
        override fun deletePending(uri: String) { pendingUri = null }
        override suspend fun createPending() = "content://media/external_primary/audio/media/9".also { pendingUri = it; created++ }
        override fun writeAndHash(uri: String) = "sha"
        override suspend fun insertRow(uri: String, sha: String, durationMs: Long): Long { rows++; return 5 }
        override fun publish(uri: String) = if (publishFails) throw SecurityException("no access") else 1
        override suspend fun queueOrSkip(id: Long, durationMs: Long) {}
        override suspend fun finish(recordingId: Long?, durationMs: Long) { done = true; partDeleted = true }
        override suspend fun keep() {}
    }

    private suspend fun pass(lock: Mutex, vararg sessions: Session, busy: (Session) -> Boolean = { false }) =
        RecorderRecovery.pass(lock, { sessions.filter { !it.done } }, busy) { FinalizeFlow.run(it) }

    @Test
    fun aFailedSaveSucceedsInTheSameProcess() = runBlocking {
        val lock = Mutex()
        val s = Session()
        s.muxFails = true
        pass(lock, s)
        assertFalse(s.done); assertFalse("the .part must survive", s.partDeleted)

        s.muxFails = false; s.publishFails = true
        pass(lock, s)
        assertFalse(s.done); assertFalse(s.partDeleted); assertEquals(1, s.rows)

        s.publishFails = false
        pass(lock, s)
        assertTrue(s.done)
        assertEquals("one row, one item", 1 to 1, s.rows to s.created)
        assertFalse("the lock is free again", lock.isLocked)
    }

    @Test
    fun twoPassesAtOnceFinalizeOneAfterTheOther() = runBlocking {
        val lock = Mutex()
        var inside = 0
        var most = 0
        val finished = mutableSetOf<Int>()
        var finalized = 0
        suspend fun run() = RecorderRecovery.pass(lock, { listOf(1, 2).filter { it !in finished } }, { false }) {
            inside++; most = maxOf(most, inside)
            repeat(5) { yield() }
            finalized++; finished += it
            inside--
        }
        val a = async { run() }
        val b = async { run() }
        a.await(); b.await()
        assertEquals(1, most)
        assertEquals("the second pass read the list after the first", 2, finalized)
    }

    @Test
    fun aSessionThatIsStillWrittenIsLeftAlone_andOneFailureDoesNotStopTheRest() = runBlocking {
        val writing = Session(1)
        val broken = Session(2).apply { muxFails = true }
        val fine = Session(3)
        pass(Mutex(), writing, broken, fine) { it.id == 1L }
        assertNull(writing.pendingUri); assertFalse(writing.done)
        assertFalse(broken.done)
        assertTrue(fine.done)
    }

    @Test
    fun onlyAStopThatCouldNotSaveIsRetried() {
        for (m in listOf(RecorderStopFlow.SAVE_FAILED, RecorderStopFlow.STOP_TIMED_OUT)) assertTrue(RecorderStopFlow.unsaved(RecorderStopFlow.Outcome(null, m)))
        assertFalse(RecorderStopFlow.unsaved(RecorderStopFlow.Outcome(5, null)))
        assertFalse(RecorderStopFlow.unsaved(RecorderStopFlow.Outcome(null, RecorderStopFlow.NOTHING_RECORDED)))
    }
}
