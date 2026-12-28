package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.data.summaries.SummaryBackoff
import io.github.stopthinkingman.kirok.data.summaries.SummaryHold

internal sealed interface SendOutcome {
    /** The bridge returned a summary. */
    data object Sent : SendOutcome
    /** Nothing more to do for this item (not eligible, or the user must act). */
    data object Skipped : SendOutcome
    /** Only this item failed for now. */
    data object Retry : SendOutcome
    data object Offline : SendOutcome
    data object Wifi : SendOutcome
    /** The whole bridge refuses ([SummaryBackoff.bridgeWide]). */
    data class BridgeStop(val retryAfterSec: Long?, val slow: Boolean = false) : SendOutcome
}

/**
 * The order and stop rules of one summary pass, free of Android so the tests can drive them with a fake clock.
 * Every trigger ends up here, so the stored [SummaryHold] is checked in this one place.
 */
internal class SummaryPass(
    private val now: () -> Long,
    private val hold: suspend () -> SummaryHold,
    private val updateHold: suspend ((SummaryHold) -> SummaryHold) -> SummaryHold,
    private val consent: suspend () -> Boolean,
    private val wifiOk: suspend () -> Boolean,
) {
    data class Report(
        /** Wake the queue again after this long; null = nothing is waiting for time. */
        val retryInMs: Long? = null,
        val wifiWait: Boolean = false,
        val primaryDone: Boolean = false,
        /** A manual send went through during a hold: the bridge is back, run the others now. */
        val resumeOthers: Boolean = false,
    )

    /**
     * [manual]: the user tapped retry on one recording; it is sent even during a hold.
     * [extraWaitMs]: how long an extra still has to wait on its own, null = ready.
     */
    suspend fun <P, E> run(
        manual: Boolean,
        primaries: List<P>,
        sendPrimary: suspend (P) -> SendOutcome,
        extras: suspend () -> List<E>,
        extraWaitMs: (E) -> Long?,
        sendExtra: suspend (E) -> SendOutcome,
    ): Report {
        val held = SummaryBackoff.remainingMs(hold(), now())
        if (held > 0 && !manual) return Report(retryInMs = held)

        var sent = false
        var retry = false
        var stopped = false
        var wifiWait = false
        var primaryDone = false
        var extraDueMs: Long? = null

        /** Sends one item; false = end the pass. */
        suspend fun step(primary: Boolean, send: suspend () -> SendOutcome): Boolean {
            if (!consent()) return false
            // v3.1 §1.5: decided per item with the latest settings and network. A hold writes nothing to the row.
            if (!wifiOk()) { wifiWait = true; return false }
            // Another summary work met the refusal meanwhile.
            if (!manual && SummaryBackoff.remainingMs(hold(), now()) > 0) { stopped = true; return false }
            val startedAt = now()
            return when (val o = send()) {
                SendOutcome.Sent -> {
                    sent = true
                    if (primary) primaryDone = true
                    updateHold { SummaryBackoff.afterSuccess(it, startedAt) }
                    true
                }
                SendOutcome.Skipped -> { if (primary) primaryDone = true; true }
                SendOutcome.Retry -> { retry = true; true }
                // PC unreachable: don't make every pending item wait out its own connect timeout.
                SendOutcome.Offline -> { retry = true; false }
                // Switched to mobile data after the check above: nothing was sent, wait for Wi-Fi.
                SendOutcome.Wifi -> { wifiWait = true; false }
                is SendOutcome.BridgeStop -> {
                    updateHold { SummaryBackoff.afterBridgeError(it, now(), o.retryAfterSec, manual, o.slow) }
                    stopped = true
                    false
                }
            }
        }

        var go = true
        for (p in primaries) if (!step(true) { sendPrimary(p) }) { go = false; break }
        // §6.9: a new recording's primary summary waiting always goes first: extras wait.
        if (go && !retry) for (e in extras()) {
            // Before the item's own wait: on mobile data a waiting row must not arm the retry timer (W4).
            if (!wifiOk()) { wifiWait = true; break }
            val wait = extraWaitMs(e)
            if (wait != null) { extraDueMs = minOf(extraDueMs ?: wait, wait); continue }
            if (!step(false) { sendExtra(e) }) break
        }

        val after = when {
            stopped || wifiWait -> hold()
            !retry -> updateHold { SummaryBackoff.afterCleanPass(it, now()) }
            manual -> hold()
            else -> updateHold { SummaryBackoff.afterOtherRetry(it, sent) }
        }
        val open = SummaryBackoff.remainingMs(after, now())
        val retryIn = when {
            stopped -> open.coerceAtLeast(1_000)
            retry -> maxOf(open, minOf(SummaryBackoff.delayMs(after.failures), extraDueMs ?: Long.MAX_VALUE))
            else -> extraDueMs?.coerceAtLeast(open)
        }
        return Report(retryIn, wifiWait, primaryDone, resumeOthers = held > 0 && sent && open == 0L)
    }
}
