package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.data.summaries.SummaryBackoff
import io.github.stopthinkingman.kirok.data.summaries.SummaryHold
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.worker.SendOutcome
import io.github.stopthinkingman.kirok.worker.SummaryPass
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Item 9 (audit 6): bridge-wide refusals stop the pass and hold every trigger. All times come from a fake clock. */
class SummaryBackoffTest {
    private val min = 60_000L

    /** A phone with pending recordings and one stored hold; [answers] is what the bridge says per recording. */
    private inner class Phone {
        var now = 1_000_000_000L
        var hold = SummaryHold()
        var wifi = true
        val pending = linkedSetOf<Int>()
        val answers = mutableMapOf<Int, SendOutcome>()
        var default: SendOutcome = SendOutcome.Sent
        val posts = mutableListOf<Int>()
        var extras = listOf<Int>()
        var extraWait: (Int) -> Long? = { null }
        var during: (Int) -> Unit = {}

        fun pass(only: Int? = null, manual: Boolean = false): SummaryPass.Report = runBlocking {
            SummaryPass({ now }, { hold }, { f -> f(hold).also { hold = it } }, { true }, { wifi }).run(
                manual, if (only != null) listOf(only) else pending.toList(), ::send, { extras }, extraWait, ::send,
            )
        }

        private suspend fun send(id: Int): SendOutcome {
            posts += id
            during(id)
            return (answers[id] ?: default).also { if (it == SendOutcome.Sent) pending -= id }
        }
    }

    @Test fun onlyRefusalsOfTheWholeBridgeStopThePass() {
        fun api(http: Int, code: String) = SummaryBackoff.bridgeWide(BridgeException.Api(http, code, null))
        assertTrue(api(429, "rate_limited"))
        assertTrue(api(200, "rate_limited")) // a finished job: every CLI is at its limit
        assertTrue(api(503, "queue_full"))
        assertTrue(api(502, "http_502"))
        assertFalse(api(200, "timeout"))
        assertFalse(api(413, "body_too_large"))
        assertFalse(SummaryBackoff.bridgeWide(BridgeException.Offline(null)))
    }

    @Test fun refusalStopsAtTheFirstRecordingAndHoldsForRetryAfter() {
        val p = Phone().apply { pending += listOf(1, 2, 3); extras = listOf(9); default = SendOutcome.BridgeStop(1800) }
        val r = p.pass()
        assertEquals(listOf(1), p.posts)
        assertEquals(30 * min, r.retryInMs)
        assertEquals(p.now + 30 * min, p.hold.notBeforeMs)
        assertEquals(setOf(1, 2, 3), p.pending)
    }

    @Test fun everyTriggerWaitsAndRecordingsAddedMeanwhileAreSentAfterwards() {
        val p = Phone().apply { pending += 1; default = SendOutcome.BridgeStop(60) }
        p.pass()
        p.posts.clear(); p.default = SendOutcome.Sent
        p.now += 2 * min
        p.pending += 2
        // The new recording's own work and a queue-wide trigger both keep out and re-arm the same moment.
        assertEquals(3 * min, p.pass(only = 2).retryInMs)
        assertEquals(3 * min, p.pass().retryInMs)
        assertEquals(emptyList<Int>(), p.posts)
        p.now += 3 * min
        assertEquals(null, p.pass().retryInMs)
        assertEquals(listOf(1, 2), p.posts)
        assertEquals(SummaryHold(), p.hold)
    }

    @Test fun backoffDoublesUpToThirtyMinutesAndRestartsAfterASuccess() {
        val p = Phone().apply { pending += 1; default = SendOutcome.BridgeStop(null) }
        val waits = List(5) { p.pass().retryInMs!!.also { w -> p.now += w } }
        assertEquals(listOf(5, 10, 20, 30, 30).map { it * min }, waits)
        p.pending.clear(); p.pending += listOf(2, 3); p.answers[2] = SendOutcome.Sent
        assertEquals(5 * min, p.pass().retryInMs)
    }

    @Test fun aPcThatNeedsItsUserIsAskedSeldomButForGood() {
        for (code in listOf("auth_expired", "provider_unavailable")) {
            val e = BridgeException.Api(503, code, null)
            assertTrue(SummaryBackoff.bridgeWide(e) && SummaryBackoff.needsPc(e))
            val d = io.github.stopthinkingman.kirok.network.bridge.SummaryFailurePolicy.decide(e)
            assertEquals(io.github.stopthinkingman.kirok.data.model.RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.autoRetry && d.notifyUser)
        }
        val p = Phone().apply { pending += listOf(1, 2); default = SendOutcome.BridgeStop(null, slow = true) }
        val waits = List(6) { p.pass().retryInMs!!.also { w -> assertTrue(p.hold.slow); p.now += w } }
        assertEquals(listOf(1, 2, 4, 6, 6, 6).map { it * 60 * min }, waits)
        assertEquals("one request a time", 6, p.posts.size)
        assertEquals(p.hold, SummaryHold.decode(p.hold.encode()))
        p.default = SendOutcome.Sent
        p.pass()
        assertEquals(emptySet<Int>(), p.pending); assertEquals(SummaryHold(), p.hold)
    }

    @Test fun retryAfterLongerThanTheBackoffWinsAndIsCapped() {
        val h = SummaryHold()
        assertEquals(5 * min, SummaryBackoff.afterBridgeError(h, 0, 60, false).notBeforeMs)
        assertEquals(40 * min, SummaryBackoff.afterBridgeError(h, 0, 2400, false).notBeforeMs)
        assertEquals(60 * min, SummaryBackoff.afterBridgeError(h, 0, Long.MAX_VALUE, false).notBeforeMs)
        assertEquals(5 * min, SummaryBackoff.afterBridgeError(h, 0, -5, false).notBeforeMs)
    }

    @Test fun oneFailingRecordingOrAnOfflinePcNeverHoldsTheOthers() {
        val p = Phone().apply { pending += listOf(1, 2); answers[1] = SendOutcome.Retry }
        assertEquals(5 * min, p.pass().retryInMs)
        assertEquals(listOf(1, 2), p.posts)
        assertEquals(0L, SummaryBackoff.remainingMs(p.hold, p.now))

        val off = Phone().apply { pending += listOf(1, 2); default = SendOutcome.Offline }
        assertEquals(5 * min, off.pass().retryInMs)
        assertEquals(10 * min, off.pass().retryInMs) // the timer grows, but this second trigger did try
        assertEquals(listOf(1, 1), off.posts)
    }

    @Test fun manualRetryGoesThroughAndReleasesTheOthers() {
        val p = Phone().apply { pending += listOf(1, 2); default = SendOutcome.BridgeStop(null) }
        p.pass(); p.posts.clear()
        p.now += min
        // Refused again: the automatic retry stays when it was.
        assertEquals(4 * min, p.pass(only = 2, manual = true).retryInMs)
        assertEquals(4 * min, p.pass(only = 2, manual = true).retryInMs)
        assertEquals(1, p.hold.failures)
        p.default = SendOutcome.Sent
        val r = p.pass(only = 2, manual = true)
        assertTrue(r.resumeOthers)
        assertEquals(listOf(2, 2, 2), p.posts)
        assertEquals(null, p.pass().retryInMs)
        assertEquals(emptySet<Int>(), p.pending)
    }

    @Test fun aRefusalMetByAnotherWorkStopsARunningPass() {
        val p = Phone().apply { pending += listOf(1, 2) }
        p.during = {
            p.now += 1_000
            p.hold = SummaryBackoff.afterBridgeError(p.hold, p.now, 600, false)
        }
        // Recording 1 was sent before the refusal: its late success does not lift the hold.
        assertEquals(10 * min, p.pass().retryInMs)
        assertEquals(listOf(1), p.posts)
    }

    @Test fun rateLimitedExtraWakesTheQueueWhenItIsDueNotEveryFiveMinutes() {
        val p = Phone().apply { extras = listOf(7, 8); extraWait = { if (it == 7) 42 * min else null } }
        assertEquals(42 * min, p.pass().retryInMs)
        assertEquals(listOf(8), p.posts)
        assertEquals(0, p.hold.failures)
    }

    @Test fun wifiWaitArmsNoTimer() {
        val p = Phone().apply { pending += 1; wifi = false }
        val r = p.pass()
        assertTrue(r.wifiWait)
        assertEquals(null, r.retryInMs)
        assertEquals(emptyList<Int>(), p.posts)
    }

    @Test fun aClockMovedBackDoesNotHoldForever() {
        val h = SummaryBackoff.afterBridgeError(SummaryHold(), 100L * 24 * 60 * min, 3600, false)
        assertEquals(0L, SummaryBackoff.remainingMs(h, 0))
    }

    @get:Rule val tmp = TemporaryFolder()

    @Test fun holdSurvivesARestartAndIsDroppedWithTheBridge() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }
        val h = SummaryHold(5, 2, 3)
        SettingsRepository(store, PlainCipher()) {}.updateSummaryHold { h }
        val repo = SettingsRepository(store, PlainCipher()) {}
        assertEquals(h, repo.summaryHold())
        repo.setBridge("https://pc.example.com", "test-token")
        assertEquals(SummaryHold(), repo.summaryHold())
        assertEquals(SummaryHold(), SummaryHold.decode("broken"))
        scope.coroutineContext[Job]?.cancel()
        Unit
    }

    /** REPLACE on the timer must never hit the work that POSTs. */
    @Test fun retryTimerHasItsOwnNameAndIsPausedForARestore() {
        assertFalse(WorkScheduler.SUMMARIZE_RETRY_KICK in setOf(WorkScheduler.SUMMARIZE_PENDING, WorkScheduler.SUMMARIZE_RETRY))
        assertTrue(WorkScheduler.SUMMARIZE_RETRY_KICK in WorkScheduler.RESTORE_CANCEL_WORKS)
    }

    /** The PC waits for its user, 7 hours in: a try by hand, an hour before the next one, does not put that off. */
    @Test fun aTryByHandDoesNotPutOffTheNextOne() {
        val hour = 60 * min
        var h = SummaryHold()
        for (t in listOf(0L, hour, 3 * hour)) h = SummaryBackoff.afterBridgeError(h, t, null, manual = false, slow = true)
        assertEquals(7 * hour, h.notBeforeMs)
        assertEquals(h.notBeforeMs, SummaryBackoff.afterBridgeError(h, 6 * hour, null, manual = true, slow = true).notBeforeMs)
        assertEquals("only without a hold", 12 * hour, SummaryBackoff.afterBridgeError(h, 8 * hour, null, manual = true, slow = true).notBeforeMs)
        // Another reason than before: not later than it was, and what the bridge asks for counts.
        assertEquals(6 * hour + 5 * min, SummaryBackoff.afterBridgeError(h, 6 * hour, null, manual = true).notBeforeMs)
        val short = SummaryBackoff.afterBridgeError(SummaryHold(), 0, null, manual = false)
        assertEquals(short.notBeforeMs, SummaryBackoff.afterBridgeError(short, min, null, manual = true, slow = true).notBeforeMs)
        assertEquals(min + 20 * min, SummaryBackoff.afterBridgeError(short, min, 20 * 60, manual = true).notBeforeMs)
    }
}
