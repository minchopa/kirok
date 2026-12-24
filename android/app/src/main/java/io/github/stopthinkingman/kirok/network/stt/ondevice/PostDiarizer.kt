package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeReason
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.stt.MaiSpeakers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Adds speakers to a stored transcript that came back without any, on this phone (spec §4). The transcript is safe
 * before this starts, so every way out leaves a plain transcript and a reason, never a failed recording. Nothing here
 * talks to the network.
 *
 * Only the holder of [heavy] works, and it works through the whole queue: a job added meanwhile is taken by the holder
 * instead of waiting in a second foreground service. No Android in here; [Env] is the phone.
 */
internal class PostDiarizer(
    private val jobs: DiarizeJobs,
    private val apply: DiarizeApply,
    private val spool: PcmSpool,
    private val env: Env,
    private val heavy: Mutex = DiarizeStep.HEAVY,
) {
    class Source(val name: String, val durationMs: Long, val transcript: Transcript?, val userSpeakers: Boolean, val hasAudio: Boolean)
    class Settings(val on: Boolean, val chargeOnlyLong: Boolean, val restoring: Boolean)
    class Power(val charging: Boolean, val percent: Int)
    class Heap(val max: Long, val used: Long)

    /** Why the worker was stopped. */
    enum class Stop { SYSTEM, TIME_LIMIT, RESTORE, CANCELLED }

    interface Env {
        suspend fun settings(): Settings
        /** Null: gone or deleted. */
        suspend fun source(id: Long): Source?
        /** The native separation with the installed models, null when one is missing. Closed when the run is over. */
        fun open(): Separator?
        fun power(): Power
        fun heap(): Heap
        /** Gives back memory nobody uses any more; [heap] counts it as used until then. */
        fun collect()
        suspend fun decode(id: Long, mediaCodecOnly: Boolean, out: PcmSpool.Writer)
        fun stopCause(): Stop
        /** Voice names for the new speakers. */
        suspend fun identify(id: Long)
        /** Lets the summary go, once ([DiarizeJobs.releaseHold]). */
        suspend fun releaseSummary(id: Long)
        /** The job waits in [state]: arrange what wakes it. */
        suspend fun waiting(id: Long, state: DiarizeState)
        /** Stopped, and this one is next: start another worker. */
        suspend fun again(id: Long)
        suspend fun done(id: Long, name: String, speakers: Int)
    }

    interface Separator : AutoCloseable {
        /** [people]: how many the user asked for in "다시 나누기", 0 for the setting. */
        fun process(audio: FloatArray, people: Int): List<DiarizationRules.Segment>?
    }

    /**
     * Runs every queued job. [foreground] shows the notification for a recording and says whether the process really is
     * in the foreground; without it nothing starts, whatever the length.
     *
     * Works that came meanwhile found the holder busy and ended. So a holder that is stopped asks for a new one, once it
     * has let go: sooner, the new one would find it busy too.
     */
    suspend fun drain(foreground: suspend (name: String, durationMs: Long) -> Boolean) {
        try {
            while (true) {
                if (env.settings().restoring) return
                val id = jobs.nextQueued() ?: return
                // Someone else is at it: it looks at the queue again after letting go, and the row is already there.
                if (!heavy.tryLock()) return
                val moved = try { one(id, foreground) } finally { heavy.unlock() }
                if (!moved) return
            }
        } catch (e: CancellationException) {
            // The end of a restore starts the queue itself.
            withContext(NonCancellable) { if (!env.settings().restoring) jobs.nextQueued()?.let { env.again(it) } }
            throw e
        }
    }

    private sealed interface Gate {
        class Go(val source: Source, val separator: Separator) : Gate
        class No(val state: DiarizeState, val reason: DiarizeReason?) : Gate
    }

    private suspend fun gate(job: DiarizeJobEntity): Gate {
        val id = job.recordingId
        val s = env.settings()
        fun skip(r: DiarizeReason) = Gate.No(DiarizeState.SKIPPED, r)
        val src = env.source(id) ?: return skip(DiarizeReason.NO_AUDIO)
        if (!job.manual && !s.on) return skip(DiarizeReason.OFF)
        val t = src.transcript
        if (t == null || !(if (job.people > 0) again(t) else eligible(t)) || TranscriptKey.of(t) != job.transcriptKey) return skip(DiarizeReason.TRANSCRIPT_CHANGED)
        if ((!job.manual || job.people > 0) && src.userSpeakers) return skip(DiarizeReason.HAS_NAMES)
        if (!src.hasAudio) return skip(DiarizeReason.NO_AUDIO)
        precheck(src.durationMs)?.let { return skip(it) }
        val separator = env.open() ?: return Gate.No(DiarizeState.WAIT_MODEL, DiarizeReason.NO_MODEL)
        val p = env.power()
        if (!DiarizationRules.powerOk(src.durationMs, p.charging, p.percent, s.chargeOnlyLong)) {
            separator.close()
            return Gate.No(DiarizeState.WAIT_CHARGE, null)
        }
        return Gate.Go(src, separator)
    }

    /**
     * An hour of sound is 230 MB, about half of the heap. What the separation before this one used counts as used until
     * it is collected, so "too little" is believed only after that. [later]: asked for a recording whose turn has not come:
     * what the running job holds will be free by then.
     */
    private suspend fun precheck(durationMs: Long, later: Boolean = false): DiarizeReason? {
        fun now(all: Boolean = false) = env.heap().let { DiarizationRules.precheck(durationMs, it.max, if (all) 0L else it.used, spool.usableSpace()) }
        var skip = now()
        if (skip == DiarizationRules.Skip.NO_MEMORY && later && heavy.isLocked) skip = now(all = true)
        for (i in 1..COLLECT_TRIES) {
            if (skip != DiarizationRules.Skip.NO_MEMORY) break
            env.collect()
            skip = now()
            if (skip == DiarizationRules.Skip.NO_MEMORY && i < COLLECT_TRIES) delay(COLLECT_WAIT_MS)
        }
        return skip?.let(::reasonOf)
    }

    /**
     * May the summary wait for the speakers of [t], which is about to be stored? Only when the separation can start soon: on, both
     * models here, nothing that rules it out. Otherwise the summary is made at once, as before.
     */
    suspend fun shouldHold(id: Long, t: Transcript): Boolean {
        if (!eligible(t) || !env.settings().on) return false
        val src = env.source(id) ?: return false
        if (!src.hasAudio || src.userSpeakers || precheck(src.durationMs, later = true) != null) return false
        return env.open()?.use { true } ?: false
    }

    /** Could this phone separate a recording of [durationMs]? The checks of [shouldHold] that need no transcript. */
    suspend fun phone(durationMs: Long) =
        MaiSpeakers.Phone(on = env.settings().on, model = env.open()?.use { true } ?: false, fits = precheck(durationMs, later = true) == null)

    /** False: the job is where it was, so looking at the queue again would not end. */
    private suspend fun one(id: Long, foreground: suspend (String, Long) -> Boolean): Boolean {
        val job = jobs.get(id) ?: return true
        val go = when (val g = gate(job)) {
            is Gate.No -> { leave(job, g.state, g.reason); return true }
            is Gate.Go -> g
        }
        go.separator.use { separator ->
            if (!foreground(go.source.name, go.source.durationMs)) { leave(job, DiarizeState.WAIT_FOREGROUND, null); return true }
            val run = jobs.claim(id)
            if (run == null) {
                // Two interrupted attempts: this is where the job ends.
                if (jobs.get(id)?.let { DiarizeState.of(it.state).finished } == true) env.releaseSummary(id)
                return jobs.get(id)?.state != DiarizeState.QUEUED.name
            }
            try {
                work(run, go.source, separator)
            } finally {
                withContext(NonCancellable) {
                    spool.delete(PcmSpool.postKey(id))
                    val finished = jobs.get(id)?.let { DiarizeState.of(it.state).finished } == true
                    jobs.release(run)
                    if (finished) env.releaseSummary(id)
                }
            }
        }
        return true
    }

    private suspend fun work(run: DiarizeJobs.Run, src: Source, separator: Separator) {
        val id = run.recordingId
        val key = PcmSpool.postKey(id)
        val result = try {
            DiarizeStep.fill(spool, key) { mediaCodecOnly, w -> env.decode(id, mediaCodecOnly, w) }
            currentCoroutineContext().ensureActive()
            // Without the speakers of an earlier separation: one that finds nobody must not pass them off as its own.
            val outcome = DiarizeStep.run(spool, key, src.transcript!!.words.map { it.copy(speaker = null) }) { separator.process(it, run.people) }
            // The native call does not stop when the worker is stopped; its result must not be stored then.
            currentCoroutineContext().ensureActive()
            when (outcome) {
                is DiarOutcome.Assigned -> apply.apply(run, outcome.words.map { it.speaker })
                is DiarOutcome.Skipped -> {
                    val reason = reasonOf(outcome.skip)
                    jobs.settle(run, if (reason == DiarizeReason.FAILED) DiarizeState.FAILED else DiarizeState.SKIPPED, reason)
                    null
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { stopped(run) }
            throw e
        } catch (e: Exception) {
            // The recording may have been deleted, or its permission withdrawn, while it was read.
            val gone = env.source(id)?.hasAudio != true
            jobs.settle(run, if (gone) DiarizeState.SKIPPED else DiarizeState.FAILED, if (gone) DiarizeReason.NO_AUDIO else DiarizeReason.FAILED)
            null
        }
        // Deleted meanwhile: it starts over if the deletion is undone, and that is not a failed attempt.
        if (result is DiarizeApply.Result.Stale) jobs.interrupted(run, free = true)
        if (result is DiarizeApply.Result.Applied) {
            // The speakers are stored: a stop from here on must not cost their names, the notification and the PC's copy.
            withContext(NonCancellable) {
                env.identify(id)
                env.done(id, src.name, result.speakers)
            }
        }
    }

    private suspend fun stopped(run: DiarizeJobs.Run) {
        when (env.stopCause()) {
            Stop.TIME_LIMIT -> jobs.settle(run, DiarizeState.FAILED, DiarizeReason.TIME_LIMIT)
            Stop.CANCELLED -> jobs.settle(run, DiarizeState.SKIPPED, DiarizeReason.CANCELLED)
            Stop.RESTORE -> jobs.interrupted(run, free = true)
            Stop.SYSTEM -> jobs.interrupted(run, free = false)
        }
    }

    private suspend fun leave(job: DiarizeJobEntity, state: DiarizeState, reason: DiarizeReason?) {
        val id = job.recordingId
        if (!jobs.leaveQueue(id, state, reason, seen = job)) return
        // A missing model may never come: the summary does not wait for it.
        if (state.finished || state == DiarizeState.WAIT_MODEL) env.releaseSummary(id)
        if (!state.finished) env.waiting(id, state)
    }

    companion object {
        /** Words with times and no speakers, not from the on-device engine (which has its own step). */
        fun eligible(t: Transcript): Boolean =
            !t.diarized && t.words.isNotEmpty() && t.speakers.isEmpty() && t.engine?.startsWith("ondevice") != true

        /**
         * Speakers found on this phone, so the phone can look for them again: by a separation, or by the on-device engine's
         * own last step. Both used this very step on the same recording and word times.
         */
        fun again(t: Transcript): Boolean = t.diarized && t.words.isNotEmpty() && t.speakers.isNotEmpty() &&
            (t.diarizedBy == Transcript.BY_DEVICE || t.engine?.startsWith("ondevice") == true)

        private const val COLLECT_TRIES = 3
        private const val COLLECT_WAIT_MS = 300L

        /** The time a summary may wait is fixed (spec §4.7) and does not follow the estimate on the screen. */
        private const val HOLD_RTF = 0.40

        /** Transcript ready + 30 minutes to start + twice 0.40 of the length. */
        fun holdUntil(readyAtMs: Long, durationMs: Long): Long =
            readyAtMs + DiarizeJobs.START_WAIT_MS + (durationMs * HOLD_RTF * 2).toLong()

        fun reasonOf(skip: DiarizationRules.Skip): DiarizeReason = when (skip) {
            DiarizationRules.Skip.NO_MODEL -> DiarizeReason.NO_MODEL
            DiarizationRules.Skip.TOO_LONG -> DiarizeReason.TOO_LONG
            DiarizationRules.Skip.NO_MEMORY -> DiarizeReason.NO_MEMORY
            DiarizationRules.Skip.NO_SPACE -> DiarizeReason.NO_SPACE
            DiarizationRules.Skip.NO_SPEAKERS -> DiarizeReason.NO_SPEAKERS
            DiarizationRules.Skip.FAILED -> DiarizeReason.FAILED
        }
    }
}
