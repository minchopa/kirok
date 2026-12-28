package io.github.stopthinkingman.kirok.worker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One run of the transcription queue with the speaker separation beside it, in the same worker and so in the same
 * foreground service. Transcriptions stay strictly one after another; the separation is one child that works through its
 * own queue. A recording for the PC or a cloud engine never waits for it. One for the on-device engine does ([heavy]: two
 * would not fit the memory) and lets the others pass.
 *
 * New work requests queue up behind the running worker, so the run itself listens for them ([pokes]) for as long as the
 * separation keeps it alive. No Android in here.
 */
internal class TranscribePass(private val heavy: Mutex, private val pokes: StateFlow<Int>, private val env: Env) {
    enum class Outcome { DONE, RETRY, DEFERRED, DEFERRED_NETWORK, DEFERRED_CHARGE, DEFERRED_TIME, WAITS_FOR_SEPARATION }

    interface Env {
        /** The next recording to work on, leaving out [attempted]. */
        suspend fun next(attempted: Set<Long>): Long?
        /** [busy]: a separation is running or about to; an on-device transcription must not start then. */
        suspend fun process(id: Long, busy: () -> Boolean): Outcome
        /** Works through the separation queue; returns when it is empty or someone else is at it. */
        suspend fun separate()
        /** Nothing left that can go now: arrange what wakes the recordings that were put off. */
        suspend fun putOff(outcomes: Set<Outcome>)
        /** Only on-device recordings are left, and they wait. */
        suspend fun waiting(ids: Set<Long>)
    }

    suspend fun run() = coroutineScope {
        val asked = MutableStateFlow(0)
        val done = MutableStateFlow(0)
        val separator = launch {
            asked.collect { n ->
                if (n == 0) return@collect
                try {
                    env.separate()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // The transcriptions go on; the job's row says where it stopped.
                }
                done.value = n
            }
        }
        val attempted = HashSet<Long>()
        val waiting = HashSet<Long>()
        val outcomes = HashSet<Outcome>()
        var poke = pokes.value
        while (true) {
            while (true) {
                val id = env.next(attempted) ?: break
                attempted += id
                val outcome = env.process(id) { done.value < asked.value || heavy.isLocked }
                if (outcome == Outcome.WAITS_FOR_SEPARATION) waiting += id else { outcomes += outcome; asked.value++ }
            }
            env.putOff(outcomes)
            outcomes.clear()
            if (waiting.isEmpty() && done.value == asked.value) break

            val poked = coroutineScope {
                val news = launch { pokes.first { it != poke } }
                val free = launch {
                    done.first { it == asked.value }
                    if (waiting.isNotEmpty()) heavy.withLock { }
                }
                val tell = launch { if (waiting.isNotEmpty()) { delay(TELL_MS); env.waiting(waiting) } }
                select { news.onJoin { true }; free.onJoin { false } }.also { news.cancel(); free.cancel(); tell.cancel() }
            }
            if (poked) { poke = pokes.value; attempted.clear() } else attempted -= waiting
            waiting.clear()
        }
        separator.cancel()
    }

    companion object {
        /** A separation that finds nothing to do is over before this. */
        const val TELL_MS = 1_000L
        const val WAITS = "다른 녹음의 화자 분리가 끝나면 전사합니다"

        private val requests = MutableStateFlow(0)
        /** Counts every request to look at the queue ([WorkScheduler.enqueueTranscribe]) in this process. */
        val REQUESTS: StateFlow<Int> = requests
        fun poke() = requests.update { it + 1 }
    }
}
