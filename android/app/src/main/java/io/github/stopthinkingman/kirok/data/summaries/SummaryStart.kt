package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.data.db.SuspendTx
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.model.RecordingState
import kotlinx.coroutines.CancellationException

/**
 * The one place that starts the first summary of a new transcript: at once, or when the hold for speaker separation
 * ends. The hold flag, the automatic extra summaries and the recording's state change in one transaction; only the work
 * request comes after it. Lost with the process, it is made up for by [repair] and by every later pass over the pending
 * summaries.
 */
class SummaryStart(
    private val jobs: DiarizeJobs,
    private val tx: SuspendTx,
    private val env: Env,
) {
    interface Env {
        suspend fun bridgeReady(): Boolean
        suspend fun state(id: Long): RecordingState?
        suspend fun setPending(id: Long, reason: String)
        suspend fun createExtras(id: Long)
        fun enqueue(id: Long, manual: Boolean)
        fun enqueuePending()
        suspend fun notifyNoBridge(id: Long)
    }

    /** A new transcript whose summary does not wait. */
    suspend fun begin(id: Long) {
        val bridge = env.bridgeReady()
        if (tx.run { arm(id, bridge) }) sendOff(id, bridge, manual = false)
    }

    /** A new transcript whose summary waits. The caller has stored the hold with the transcript. */
    suspend fun hold(id: Long) {
        val bridge = env.bridgeReady()
        // The separation runs beside the transcriptions: it may be over already, and its summary on the way.
        tx.run { if (jobs.holdsSummary(id)) env.setPending(id, if (bridge) HELD else NO_BRIDGE) }
        if (!bridge) env.notifyNoBridge(id)
    }

    /**
     * Ends the hold. Whatever comes first (separation over, waited too long, the user) does it, the others find
     * nothing to do. True: this call started the summary.
     */
    suspend fun releaseSummary(id: Long, byUser: Boolean = false): Boolean {
        val bridge = env.bridgeReady()
        val go = try {
            tx.run { jobs.releaseHold(id) && arm(id, bridge) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Extra summaries must never keep the first one waiting for good.
            tx.run { jobs.releaseHold(id) && arm(id, bridge, extras = false) }
        }
        // Without a bridge the user was told when the transcript arrived.
        if (go && bridge) env.enqueue(id, byUser)
        return go && bridge
    }

    /** "지금 요약", another template, a retry: goes now, and exactly once. */
    suspend fun byUser(id: Long) {
        if (!releaseSummary(id, byUser = true)) env.enqueue(id, true)
    }

    /** Summaries that may be sent; the ones waiting for speakers are left out, whoever woke the pass. */
    fun <T> notHeld(list: List<T>, id: (T) -> Long): List<T> = list.filterNot { jobs.holdsSummary(id(it)) }

    /**
     * [start] marks the summary as being made. Hold and state are asked again right here, because the list may be older:
     * two passes woken together (this recording's own and the one over all pending) would otherwise both send it.
     */
    suspend fun <T> startUnlessHeld(id: Long, start: suspend () -> T?): T? = tx.run {
        if (jobs.holdsSummary(id) || env.state(id) !in WAITING) null else start()
    }

    /** Holds that are over although nobody said so (a lost timer, a killed worker). */
    suspend fun releaseDue() = jobs.dueHolds().forEach { releaseSummary(it) }

    /** App start: also those released just before the process died. */
    suspend fun repair() {
        releaseDue()
        if (jobs.releasedNotStarted().isNotEmpty() && env.bridgeReady()) env.enqueuePending()
    }

    /** Inside the transaction. False: the recording has moved on (summarized, deleted, transcribed again). */
    private suspend fun arm(id: Long, bridge: Boolean, extras: Boolean = true): Boolean {
        val state = env.state(id)
        if (state != RecordingState.TRANSCRIBED && state != RecordingState.SUMMARY_PENDING) return false
        // §6.9: extras are decided here only. Without a bridge the recording may end up with no primary, so none.
        if (bridge && extras) env.createExtras(id)
        env.setPending(id, if (bridge) PENDING else NO_BRIDGE)
        return true
    }

    private suspend fun sendOff(id: Long, bridge: Boolean, manual: Boolean) {
        if (bridge) env.enqueue(id, manual) else env.notifyNoBridge(id)
    }

    companion object {
        /** States in which the first summary has yet to start. */
        val WAITING = setOf(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING, RecordingState.RETRYING)

        const val HELD = "화자 분리 후 요약합니다"
        const val PENDING = "요약 대기 중"
        const val NO_BRIDGE = "전사 완료 · PC 브리지를 연결하면 요약됩니다"
    }
}
