package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.network.stt.SendHead
import io.github.stopthinkingman.kirok.network.stt.SendProgress
import io.github.stopthinkingman.kirok.network.stt.SendProgress.Event
import io.github.stopthinkingman.kirok.network.stt.SendProgress.Kind
import io.github.stopthinkingman.kirok.network.stt.SendRun.Room
import io.github.stopthinkingman.kirok.network.stt.SplitPlan
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.worker.RetryBook
import io.github.stopthinkingman.kirok.worker.RunRoom
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import io.github.stopthinkingman.kirok.worker.UserRetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** For how long, whether there is time, and what the button on the notification says. */
class RetryBookTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hour = 3_600_000L
    private var now = 1_765_000_000_000L
    /** A new one every time, as after a restart. */
    private fun book(dir: File) = RetryBook(dir) { now }

    /** Tries until it gives up; [next] sets the clock. Returns how many tries. */
    private fun tries(next: (wait: Long, n: Int) -> Unit): Int {
        val dir = tmp.newFolder()
        var n = 0
        while (book(dir).failed(1, n)) { n++; check(n < 5_000); next(TranscribeQueue.backoffMs(n), n) }
        return n + 1
    }

    @Test fun twoDaysFromTheFirstFailure() {
        val from = now
        tries { wait, _ -> now += wait }
        assertTrue("${(now - from) / hour}", now - from in 48 * hour..49 * hour)
    }

    @Test fun aClockThatIsSetDoesNotDecide() {
        assertTrue("back every time: it ends", tries { _, _ -> now -= 24 * hour } in 90..200)
        assertTrue("a year ahead once: it goes on", tries { wait, n -> now += if (n == 1) 365 * 24 * hour else wait } > 80)
        assertTrue("ahead every time: not at once", tries { _, _ -> now += 365 * 24 * hour } >= TranscribeQueue.MAX_ATTEMPTS)
        assertTrue("standing still: it ends", tries { _, _ -> } < 5_000)
    }

    @Test fun oneFilePerRecording() {
        val dir = tmp.newFolder("r")
        book(dir).failed(1, 0); book(dir).failed(2, 0)
        assertEquals(now, book(dir).get(1).firstMs); assertEquals(setOf(1L, 2L), book(dir).ids())
        book(dir).clear(1); assertEquals(setOf(2L), book(dir).ids())
        // Broken or gone: this failure is the first.
        File(dir, "2").writeText("{"); now += 99 * hour
        assertTrue(book(dir).failed(2, 50)); assertEquals(now, book(dir).get(2).firstMs)
        // No room for it: the row's own count ends it.
        val none = File(tmp.newFile("f"), "x")
        assertTrue(book(none).failed(1, 20)); assertFalse(book(none).failed(1, 99))
    }

    private fun row(state: RecordingState, updated: Long) = RecordingEntity(id = 1, mediaUri = "content://m/1", displayName = "a", source = RecordingSource.VOICE,
        sizeBytes = 1, durationMs = 1, dateAddedSec = 1, state = state, attempts = 5, updatedAtMs = updated)

    @Test fun setBackTheClockDoesNotHoldItUp() {
        assertFalse(TranscribeQueue.isDue(row(RecordingState.RETRYING, now), now + 1))
        val later = row(RecordingState.RETRYING, now + 24 * hour)
        assertTrue(TranscribeQueue.isDue(later, now)); assertEquals(0L, TranscribeQueue.nextRetryDelayMs(listOf(later), now))
    }

    @Test fun onlyWhatWillBeOverIsBegun() {
        val minute = 60_000L
        fun fit(e: SttEngineId, mb: Long, minutes: Long, elapsed: Long, service: Boolean = false) =
            RunRoom.fit(service, elapsed * minute, RunRoom.needMs(e, mb * 1_000_000, minutes * minute, Room.START), elapsed * minute)
        assertEquals(RunRoom.Fit.GO, fit(SttEngineId.MAI_2_5, 45, 46, 0))
        assertEquals(RunRoom.Fit.NEXT_RUN, fit(SttEngineId.MAI_2_5, 45, 46, 8))
        assertEquals("the longest MAI takes fits a run of its own", RunRoom.Fit.GO, fit(SttEngineId.MAI_2_5, 200, 120, 0))
        assertEquals(RunRoom.Fit.GO, fit(SttEngineId.GEMINI, 60, 60, 0))
        assertEquals(RunRoom.Fit.NEVER, fit(SttEngineId.GEMINI, 300, 480, 0))
        assertEquals(RunRoom.Fit.NEVER, fit(SttEngineId.LOCAL_COHERE, 100, 120, 0))
        for (e in listOf(SttEngineId.MAI_2_5, SttEngineId.GEMINI, SttEngineId.LOCAL_COHERE)) assertEquals("with the service", RunRoom.Fit.GO, fit(e, 500, 480, 100, service = true))
        // 120 MB need all of the nine minutes: a new run, a moment old, has no more to offer, so it is counted and ends with the user.
        assertEquals(RunRoom.RUN_MS, RunRoom.needMs(SttEngineId.GEMINI, 120_000_000, 60 * minute, Room.START))
        assertEquals(RunRoom.Fit.NEVER, RunRoom.fit(false, 1_000, RunRoom.RUN_MS, 1_000))
        assertEquals("made ready too slowly", RunRoom.Fit.NEVER, RunRoom.fit(false, 8 * minute, 2 * minute, 1_000))
        assertEquals(RunRoom.Fit.NEXT_RUN, RunRoom.fit(false, 8 * minute, 2 * minute, 7 * minute))
        val dir = tmp.newFolder()
        assertEquals(listOf(1, 2, 3), List(3) { book(dir).late(1) })
    }

    @Test fun whatThePressMayCost() {
        fun micros(e: SttEngineId, p: SendProgress?) = UserRetry.extraMicros(18_000_000, { it }, e) { if (it == e) p else null }
        fun p(plan: SplitPlan?, vararg events: Event) = SendProgress(SendHead(bytes = 1, durationMs = 18_000_000, model = "m", terms = emptyList(), plan = plan)).also { p -> events.forEach(p::take) }
        val mai = SttEngineId.MAI_2_5
        assertEquals(18_000_000, micros(mai, null))
        val half = SplitPlan(288_000_000, listOf(144_000_000), listOf(true, true))
        assertEquals("only the rest", 9_000_000, micros(mai, p(half, Event(Kind.SEND, 0, "a"), Event(Kind.DONE, 0, "a", text = "x"))))
        assertEquals("Gemini has it", 0, micros(SttEngineId.GEMINI, p(null, Event(Kind.SEND, 0, "a"), Event(Kind.ACCEPTED, 0, "a", job = "j"))))
        assertEquals(0, micros(SttEngineId.ON_DEVICE, null))
        assertEquals("다시 보내면 약 \$0.08가 더 들 수 있습니다.", UserRetry.costText(77_200))
        assertEquals(null, UserRetry.costText(0))
    }

    @Test fun whenThereIsAButton() {
        val stopped = row(RecordingState.NEEDS_ACTION, now)
        assertTrue(UserRetry.helps(stopped, "x"))
        assertFalse("pressed already", UserRetry.may(stopped.copy(state = RecordingState.QUEUED)))
        assertFalse("on its way", UserRetry.may(stopped.copy(state = RecordingState.TRANSCRIBING)))
        assertFalse(UserRetry.may(stopped.copy(deletedAtMs = 1))); assertFalse(UserRetry.may(stopped.copy(transcriptText = "x")))
        assertFalse(UserRetry.helps(stopped, io.github.stopthinkingman.kirok.network.stt.MaiSplit.changed(2)))
        assertFalse(UserRetry.helps(stopped, io.github.stopthinkingman.kirok.network.stt.MaiSplit.UNREADABLE))
    }
}
