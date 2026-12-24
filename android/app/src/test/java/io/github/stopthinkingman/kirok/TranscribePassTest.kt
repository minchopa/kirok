package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.worker.RunNotice
import io.github.stopthinkingman.kirok.worker.TranscribePass
import io.github.stopthinkingman.kirok.worker.TranscribePass.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Transcriptions beside a running separation. Ids from 100 on are for the on-device engine. */
class TranscribePassTest {
    private val heavy = Mutex()
    private val pokes = MutableStateFlow(0)
    private val queue = mutableListOf<Long>()
    private val log = Channel<String>(Channel.UNLIMITED)
    private val seen = mutableListOf<String>()
    private val told = mutableListOf<Set<Long>>()
    private val putOff = mutableListOf<Set<Outcome>>()

    private inner class Phone : TranscribePass.Env {
        var separate: suspend () -> Unit = {}
        var work: suspend (Long) -> Outcome = { queue -= it; Outcome.DONE }
        override suspend fun next(attempted: Set<Long>) = queue.filter { it !in attempted }.minOrNull()
        override suspend fun process(id: Long, busy: () -> Boolean): Outcome {
            if (id >= 100 && busy()) return Outcome.WAITS_FOR_SEPARATION
            say("$id")
            return if (id >= 100) heavy.withLock { work(id) } else work(id)
        }
        override suspend fun separate() = separate.invoke()
        override suspend fun putOff(outcomes: Set<Outcome>) { this@TranscribePassTest.putOff += outcomes.toSet() }
        override suspend fun waiting(ids: Set<Long>) { told += ids.toSet() }
    }
    private val phone = Phone()
    private fun say(s: String) { seen += s; log.trySend(s) }
    private suspend fun until(s: String) = withTimeout(5_000) { while (log.receive() != s) Unit }
    private fun CoroutineScope.start(): Job = launch { TranscribePass(heavy, pokes, phone).run() }
    private fun add(id: Long) { queue += id; pokes.value++ }

    /** The first transcription leaves a separation that lasts until [gate]. */
    private fun long(gate: CompletableDeferred<Unit>) {
        var once = false
        phone.separate = { if (!once) { once = true; heavy.withLock { say("separating"); gate.await(); say("separated") } } }
    }

    @Test fun aRecordingThatArrivesDuringASeparationIsTranscribedMeanwhile() = runBlocking {
        val gate = CompletableDeferred<Unit>(); long(gate)
        queue += 1
        val run = start()
        until("separating")
        add(2); until("2")
        add(3); until("3")
        assertFalse("separated" in seen)
        assertTrue("the run keeps the service for the separation", run.isActive)
        gate.complete(Unit)
        withTimeout(5_000) { run.join() }
        assertEquals(listOf("1", "separating", "2", "3", "separated"), seen)
    }

    @Test fun theOnDeviceEngineWaitsAndLetsTheOthersPass() = runBlocking {
        val gate = CompletableDeferred<Unit>(); long(gate)
        queue += listOf(1L, 100L)
        val run = start()
        until("separating")
        add(2); until("2")
        withTimeout(5_000) { while (told.isEmpty()) kotlinx.coroutines.delay(20) }
        assertEquals(setOf(100L), told.first())
        gate.complete(Unit)
        withTimeout(5_000) { run.join() }
        assertEquals(listOf("1", "separating", "2", "separated", "100"), seen)
    }

    @Test fun aSeparationInAnotherWorkerIsWaitedForToo() = runBlocking {
        heavy.lock()
        queue += listOf(100L, 101L, 1L)
        val run = start()
        until("1")
        repeat(20) { yield() }
        assertEquals(listOf("1"), seen)
        heavy.unlock()
        withTimeout(5_000) { run.join() }
        assertEquals(listOf("1", "100", "101"), seen)
        assertFalse(heavy.isLocked)
    }

    @Test fun oneAtATime() = runBlocking {
        val gate = CompletableDeferred<Unit>(); long(gate)
        var now = 0; var most = 0
        phone.work = { now++; most = maxOf(most, now); yield(); yield(); now--; queue -= it; Outcome.DONE }
        queue += 1
        val run = start(); until("separating")
        repeat(5) { add(2L + it) }
        until("6"); gate.complete(Unit); run.join()
        assertEquals(1, most)
        assertEquals("each once", (1..6).map { "$it" }, seen.filter { it[0].isDigit() }.sorted())
    }

    @Test fun aRetryThatComesDueDuringTheSeparationRuns() = runBlocking {
        val gate = CompletableDeferred<Unit>(); long(gate)
        var tries = 0
        phone.work = { id -> if (id == 2L && ++tries == 1) Outcome.RETRY else { queue -= id; Outcome.DONE } }
        queue += listOf(1L, 2L)
        val run = start()
        until("2")
        withTimeout(5_000) { while (putOff.isEmpty()) yield() }
        assertEquals("its timer is set before the wait", setOf(Outcome.DONE, Outcome.RETRY), putOff.first())
        repeat(20) { yield() }
        assertEquals("not again before that", 1, tries)
        pokes.value++ // the timer
        until("2")
        gate.complete(Unit); run.join()
        assertEquals(2, tries)
    }

    @Test fun aFailedSeparationDoesNotStopTheTranscriptions() = runBlocking {
        phone.separate = { say("boom"); throw OutOfMemoryError() }
        queue += listOf(1L, 2L)
        withTimeout(5_000) { start().join() }
        assertEquals(listOf("1", "2"), seen.filter { it != "boom" })
        assertTrue("boom" in seen)
    }

    @Test fun aStoppedWorkerStopsBoth() = runBlocking {
        var stopped = 0
        phone.separate = { try { say("separating"); awaitCancellation() } finally { stopped++ } }
        phone.work = { id -> if (id == 1L) Outcome.DONE else try { say("busy"); awaitCancellation() } finally { stopped++ } }
        queue += listOf(1L)
        val run = start(); until("separating")
        add(2); until("busy")
        withTimeout(5_000) { run.cancelAndJoin() }
        assertEquals(2, stopped)
    }

    @Test fun nothingToDoEndsAtOnce() = runBlocking {
        withTimeout(1_000) { start().join() }
        assertEquals(emptyList<String>(), seen)
    }

    @Test fun oneNotificationForBothSides() = runBlocking {
        val shown = mutableListOf<RunNotice.Notice>(); var accept = true
        val n = RunNotice { shown += it; accept }
        assertTrue(n.transcribing("가", onDevice = false))
        assertTrue(n.separating("기기에서 화자 분리 중 · 약 3분", "나"))
        n.transcribed()
        n.transcribing("다", onDevice = false)
        n.separated()
        assertEquals(
            listOf("녹음 전사 중", "녹음 전사 중 · 화자 분리도 진행 중", "기기에서 화자 분리 중 · 약 3분", "녹음 전사 중 · 화자 분리도 진행 중", "녹음 전사 중"),
            shown.map { it.title },
        )
        assertEquals(listOf("가", "가", "나", "다", "다"), shown.map { it.text })
        assertEquals("both kinds of service while both run", listOf(false to true, true to true, true to false, true to true, false to true), shown.map { it.media to it.data })
        shown.clear()
        n.matching("다")
        assertEquals("the phone itself works, nothing is sent", listOf(RunNotice.Notice("전사 완료 · 화자 맞추는 중", "다", media = true, data = false)), shown)
        accept = false
        assertTrue("a refused update does not take the service away", n.separating("x", "y"))
        assertFalse(RunNotice { false }.separating("x", "y"))
    }
}
