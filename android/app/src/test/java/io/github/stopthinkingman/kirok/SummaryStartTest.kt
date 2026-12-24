package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.summaries.SummaryStart
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The first summary of a transcript is started exactly once, whoever ends the hold and whenever the app dies. */
class SummaryStartTest {
    private val x = SeparationDb()
    private val env get() = x.summaryEnv
    private val s get() = x.summaries
    @After fun close() = x.close()

    /** A summary that an earlier version made wait for the speakers. */
    private fun held(id: Long = 1, until: Long = x.now + 99_999_999) {
        x.recording(id)
        x.db.exec("UPDATE recordings SET stateReason = '화자 분리 후 요약합니다' WHERE id = ?", listOf(id))
        x.queue(id, holdUntilMs = until)
    }
    private fun reason(id: Long = 1) = x.db.query("SELECT stateReason AS r FROM recordings WHERE id = ?", listOf(id)).single()["r"]

    @Test fun withoutAHoldItStartsAtOnce() = runBlocking {
        x.recording(1, "TRANSCRIBED")
        s.begin(1)
        assertEquals(listOf(1L to false), env.enqueued)
        assertEquals(listOf(1L), env.extras)
        assertEquals("SUMMARY_PENDING" to SummaryStart.PENDING, x.state(1) to reason())
    }

    @Test fun aHeldSummaryStartsOnceForManyReleases() = runBlocking {
        held()
        assertEquals(emptyList<Any>(), env.enqueued)
        assertTrue(s.releaseSummary(1))
        assertFalse(s.releaseSummary(1))
        s.releaseDue(); s.repair()
        assertEquals(listOf(1L to false), env.enqueued)
        assertEquals(listOf(1L), env.extras)
        assertEquals(SummaryStart.PENDING, reason())
    }

    @Test fun summarizeNowThenTheSeparationEnds() = runBlocking {
        held()
        s.byUser(1)
        assertEquals(listOf(1L to true), env.enqueued)
        x.jobs.settle(x.jobs.claim(1)!!, DiarizeState.DONE, speakersRev = 1)
        assertFalse(s.releaseSummary(1))
        assertEquals("still one", listOf(1L to true), env.enqueued)
    }

    @Test fun theAppDiesBetweenTheReleaseAndTheWorkRequest() = runBlocking {
        held()
        env.dieBeforeEnqueue = true
        assertTrue(runCatching { s.releaseSummary(1) }.isFailure)
        env.dieBeforeEnqueue = false
        assertFalse("already released", x.jobs.holdsSummary(1))
        assertEquals(listOf(1L), x.jobs.releasedNotStarted())
        s.repair()
        assertEquals(1, env.pendingPasses)
        assertEquals("extras were stored with the release", listOf(1L), env.extras)
        x.db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 1")
        s.repair()
        assertEquals("nothing left to make up for", 1, env.pendingPasses)
    }

    /** Whatever its separation was doing when the app was updated, and however long it might still have waited. */
    @Test fun afterTheUpdateNoSummaryWaitsAnyMore() = runBlocking {
        for (id in 1L..7L) held(id)
        x.jobs.leaveQueue(2, DiarizeState.WAIT_CHARGE, null)
        x.jobs.leaveQueue(3, DiarizeState.WAIT_FOREGROUND, null)
        x.jobs.leaveQueue(4, DiarizeState.WAIT_MODEL, null)
        x.jobs.claim(5)
        x.jobs.settle(x.jobs.claim(6)!!, DiarizeState.DONE, speakersRev = 1)
        x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 7")
        s.repair()
        assertEquals((1L..6L).map { it to false }, env.enqueued)
        assertEquals((1L..6L).toList(), env.extras)
        for (id in 1L..6L) { assertFalse(x.jobs.holdsSummary(id)); assertEquals(SummaryStart.PENDING, reason(id)) }
        assertEquals("the separation itself goes on", "WAIT_CHARGE" to "RUNNING", x.job(2).state to x.job(5).state)
        x.db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 7")
        s.releaseDue()
        assertEquals("its deletion was undone", 7L to false, env.enqueued.last())
        s.releaseDue(); s.repair()
        assertEquals("each once", 7, env.enqueued.size)
    }

    @Test fun failingExtrasDoNotKeepTheSummaryWaiting() = runBlocking {
        held()
        env.failExtras = true
        assertTrue(s.releaseSummary(1))
        assertEquals(listOf(1L to false), env.enqueued)
    }

    @Test fun withoutABridgeTheHoldEndsAndTheUserIsToldOnce() = runBlocking {
        env.bridge = false
        held()
        assertFalse(s.releaseSummary(1))
        assertEquals(SummaryStart.NO_BRIDGE, reason())
        assertEquals("told when the transcript arrived", emptyList<Long>(), env.told)
        assertEquals(emptyList<Any>(), env.enqueued)
        assertEquals("no extra may become the first summary", emptyList<Long>(), env.extras)
        assertFalse(x.jobs.holdsSummary(1))
        // The bridge switched off while the summary waited: the usual pass over pending ones takes it later.
        assertEquals("SUMMARY_PENDING", x.state(1))
    }

    @Test fun aDeletedOrSummarizedRecordingIsLeftAlone() = runBlocking {
        held(1); held(2)
        x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        x.db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 2")
        assertFalse(s.releaseSummary(1)); assertFalse(s.releaseSummary(2))
        assertEquals(emptyList<Any>(), env.enqueued)
        assertEquals("DONE", x.state(2))
        x.db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 1")
        assertTrue("the deletion was undone", s.releaseSummary(1))
    }

    @Test fun aPassOverPendingSummariesLeavesHeldOnesAlone() = runBlocking {
        held(1); x.recording(2)
        assertEquals(listOf(2L), s.notHeld(listOf(1L, 2L)) { it })
        var started = 0
        assertEquals("held after the list was read", null, s.startUnlessHeld(1) { ++started })
        assertEquals(0, started)
        s.releaseSummary(1)
        assertEquals(1, s.startUnlessHeld(1) { ++started })
        assertEquals(listOf(1L, 2L), s.notHeld(listOf(1L, 2L)) { it })
    }

    @Test fun twoPassesWokenTogetherSendItOnce() = runBlocking {
        x.recording(1, "TRANSCRIBED"); s.begin(1)
        var started = 0
        suspend fun pass() = s.startUnlessHeld(1) { x.db.exec("UPDATE recordings SET state = 'SUMMARIZING' WHERE id = 1"); ++started }
        assertEquals(1, pass())
        assertEquals("the other pass is sending it", null, pass())
        x.db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 1")
        assertEquals("the other pass has finished it", null, pass())
        assertEquals(1, started)
        x.db.exec("UPDATE recordings SET state = 'RETRYING' WHERE id = 1")
        assertEquals("a retry goes", 2, pass())
    }

    @Test fun aNewTranscriptReplacesTheHold() = runBlocking {
        held(); s.releaseSummary(1)
        held2()
        assertTrue(s.releaseSummary(1))
        assertEquals(2, env.enqueued.size)
    }

    private fun held2() { x.db.exec("UPDATE recordings SET state = 'TRANSCRIBED' WHERE id = 1"); x.queue(1, holdUntilMs = x.now + 5) }
}
