package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeReason
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rows of `diarize_jobs`: attempts, a dead process, and the summary that waits. */
class DiarizeJobsTest {
    private val x = SeparationDb()
    private val jobs get() = x.jobs
    @After fun close() = x.close()

    /** What is left when the process dies: the rows, and nothing in memory. */
    private fun afterDeath() = DiarizeJobs(x.db) { x.now }

    @Test fun aJobRunsOnceAtATimeAndEndsOnce() {
        x.recording(1); x.queue(1)
        val run = jobs.claim(1)!!
        assertNull("already running", jobs.claim(1))
        assertEquals("RUNNING" to 1, x.job(1).let { it.state to it.attempts })
        assertTrue(jobs.settle(run, DiarizeState.SKIPPED, DiarizeReason.NO_SPEAKERS))
        assertFalse("over", jobs.settle(run, DiarizeState.DONE, speakersRev = 3))
        assertEquals("SKIPPED" to "NO_SPEAKERS", x.job(1).let { it.state to it.reason })
    }

    @Test fun twoInterruptedAttemptsAreTheEndAndTheButtonStartsCountingAgain() {
        x.recording(1); x.queue(1)
        assertTrue(jobs.interrupted(jobs.claim(1)!!.also { }, free = false))
        // The first run object is still registered until its worker lets go.
        val again = afterDeath()
        val second = again.claim(1)!!
        assertEquals(2, x.job(1).attempts)
        assertFalse("no third attempt", again.interrupted(second, free = false))
        assertEquals("FAILED" to "INTERRUPTED", x.job(1).let { it.state to it.reason })
        again.release(second)
        assertTrue(again.request(1, TranscriptKey.of(x.plain)))
        assertEquals(listOf<Any?>("QUEUED", 0, null, true), x.job(1).let { listOf(it.state, it.attempts, it.reason, it.manual) })
        assertNotNull(again.claim(1))
        assertEquals(1, x.job(1).attempts)
    }

    @Test fun aRestoreGivesTheAttemptBack() {
        x.recording(1); x.queue(1)
        val run = jobs.claim(1)!!
        assertTrue(jobs.interrupted(run, free = true))
        assertEquals("QUEUED" to 0, x.job(1).let { it.state to it.attempts })
    }

    @Test fun startUpRepairsRowsOfADeadProcessOnly() {
        x.recording(1); x.queue(1); x.recording(2); x.queue(2)
        val dead = afterDeath()
        dead.claim(1)
        val live = jobs.claim(2)!!
        jobs.repair()
        assertEquals("QUEUED" to 1, x.job(1).let { it.state to it.attempts })
        assertEquals("RUNNING", x.job(2).state)
        assertNotNull(jobs.current(live))
        // Killed a second time: the end, with the reason that offers the button.
        afterDeath().claim(1)
        jobs.repair()
        assertEquals("FAILED" to "INTERRUPTED", x.job(1).let { it.state to it.reason })
    }

    @Test fun aNewTranscriptMakesTheOldRunStale() {
        x.recording(1); x.queue(1)
        val run = jobs.claim(1)!!
        x.queue(1)
        assertNull(jobs.current(run))
        assertFalse(jobs.settle(run, DiarizeState.DONE, speakersRev = 1))
        assertEquals("QUEUED" to 0, x.job(1).let { it.state to it.attempts })
        jobs.release(run)
        assertNotNull("the new one can start", jobs.claim(1))
    }

    @Test fun waitingJobsAreWokenOnce() {
        x.recording(1); x.queue(1); x.recording(2); x.queue(2)
        jobs.leaveQueue(1, DiarizeState.WAIT_MODEL, DiarizeReason.NO_MODEL)
        jobs.leaveQueue(2, DiarizeState.WAIT_CHARGE, null)
        assertEquals(listOf(1L), jobs.wake(DiarizeState.WAIT_MODEL))
        assertEquals("the second download finds nothing", emptyList<Long>(), jobs.wake(DiarizeState.WAIT_MODEL))
        assertEquals("WAIT_CHARGE", x.job(2).state)
        assertNull(x.job(1).reason)
    }

    @Test fun theButtonGoesFirstAndADeletedRecordingWaits() {
        x.recording(1); x.queue(1); x.recording(2); x.queue(2); x.now++
        x.recording(3); jobs.request(3, "k")
        assertEquals(3L, jobs.nextQueued())
        x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 3")
        assertEquals(1L, jobs.nextQueued())
    }

    @Test fun aRunningJobCannotBeRequestedAgain() {
        x.recording(1); x.queue(1)
        jobs.claim(1)
        assertFalse(jobs.request(1, "other"))
        assertEquals("RUNNING" to TranscriptKey.of(x.plain), x.job(1).let { it.state to it.transcriptKey })
    }

    @Test fun aHoldIsReleasedExactlyOnce() {
        x.recording(1); x.queue(1, holdUntilMs = x.now + 10)
        assertTrue(jobs.holdsSummary(1))
        assertTrue(jobs.releaseHold(1))
        assertFalse(jobs.releaseHold(1))
        assertFalse(jobs.holdsSummary(1))
        x.recording(2); x.queue(2)
        assertFalse("never held", jobs.releaseHold(2))
    }

    @Test fun aDeletedRecordingKeepsItsHoldForTheUndo() {
        x.recording(1); x.queue(1, holdUntilMs = x.now)
        x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        assertFalse(jobs.releaseHold(1))
        x.db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 1")
        assertTrue(jobs.releaseHold(1))
        // Deleted for good: the row goes with it.
        x.db.exec("DELETE FROM recordings WHERE id = 1")
        assertNull(jobs.get(1))
    }

    /** The verdict on an automatic job must not swallow the button pressed while it was being reached. */
    @Test fun aVerdictCountsOnlyForTheRequestItWasMadeFor() {
        x.recording(1); x.queue(1)
        val seen = jobs.get(1)!!
        jobs.request(1, "k")
        assertFalse(jobs.leaveQueue(1, DiarizeState.SKIPPED, DiarizeReason.OFF, seen))
        assertEquals("QUEUED" to true, x.job(1).let { it.state to it.manual })
        assertTrue(jobs.leaveQueue(1, DiarizeState.WAIT_CHARGE, null, jobs.get(1)))
        assertFalse("not queued any more", jobs.leaveQueue(1, DiarizeState.SKIPPED, DiarizeReason.OFF))
        assertEquals("WAIT_CHARGE", x.job(1).state)
    }

    @Test fun whenAHoldIsDue() {
        val start = x.now
        val until = start + 60 * 60_000
        for (id in 1L..5L) { x.recording(id); x.queue(id, holdUntilMs = until) }
        jobs.leaveQueue(2, DiarizeState.WAIT_CHARGE, null)
        jobs.leaveQueue(3, DiarizeState.WAIT_FOREGROUND, null)
        jobs.claim(4)
        jobs.leaveQueue(5, DiarizeState.WAIT_MODEL, DiarizeReason.NO_MODEL)
        assertEquals("a missing model never holds", listOf(5L), jobs.dueHolds(start))
        val half = start + DiarizeJobs.START_WAIT_MS
        assertEquals(listOf(5L), jobs.dueHolds(half - 1))
        assertEquals("not started for 30 minutes; the running one may go on", listOf(1L, 2L, 3L, 5L), jobs.dueHolds(half))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), jobs.dueHolds(until))
    }

    @Test fun aJobThatEndedWithoutReleasingIsDue() {
        x.recording(1); x.queue(1, holdUntilMs = x.now + 99_999_999)
        val run = jobs.claim(1)!!
        jobs.settle(run, DiarizeState.DONE, speakersRev = 1)
        assertEquals("its own worker is about to do it", emptyList<Long>(), jobs.dueHolds())
        assertEquals("the worker died first", listOf(1L), afterDeath().dueHolds())
    }

    @Test fun doneRememberTheRevisionWithSpeakers() {
        x.recording(1); x.queue(1)
        assertNull(x.job(1).speakersRev)
        jobs.settle(jobs.claim(1)!!, DiarizeState.DONE, speakersRev = 4)
        assertEquals(4, x.job(1).speakersRev)
    }

    @Test fun theNumberOfPeopleOutlivesEverythingInBetween() {
        x.recording(1)
        assertTrue("no job before: the on-device engine found them itself", jobs.requestAgain(1, "k", 8))
        assertEquals("not twice", false, jobs.requestAgain(1, "k", 3))
        jobs.leaveQueue(1, DiarizeState.WAIT_CHARGE, null)
        assertFalse(jobs.requestAgain(1, "k", 3))
        jobs.wake(DiarizeState.WAIT_CHARGE)
        val dead = jobs.claim(1)!!
        assertEquals(8, dead.people)
        val next = afterDeath()
        next.repair()
        assertEquals(listOf<Any?>("QUEUED", 8, 1), x.job(1).let { listOf(it.state, it.people, it.attempts) })
        val run = next.claim(1)!!
        assertEquals(8, run.people)
        next.interrupted(run, free = true); next.release(run)
        assertEquals(8, next.claim(1)!!.people)
    }

    @Test fun anotherTryKeepsWhatTheLastOneFound() {
        x.recording(1); x.queue(1)
        val first = jobs.claim(1)!!; jobs.settle(first, DiarizeState.DONE, speakersRev = 4); jobs.release(first)
        assertTrue(jobs.requestAgain(1, x.job(1).transcriptKey!!, 3))
        val run = jobs.claim(1)!!
        assertFalse("running", jobs.requestAgain(1, "k", 2))
        jobs.settle(run, DiarizeState.FAILED, io.github.stopthinkingman.kirok.data.diarize.DiarizeReason.FAILED); jobs.release(run)
        assertEquals(listOf<Any?>("FAILED", "FAILED", 4, 3), x.job(1).let { listOf(it.state, it.reason, it.speakersRev, it.people) })
        assertTrue(runCatching { jobs.requestAgain(1, "k", 9) }.isFailure)
        assertTrue(runCatching { jobs.requestAgain(1, "k", 1) }.isFailure)
        assertTrue(jobs.request(1, "k"))
        assertEquals("the plain button asks for no number", 0, x.job(1).people)
        x.queue(1)
        assertEquals("a new transcript starts from nothing", null, x.job(1).speakersRev)
    }
}
