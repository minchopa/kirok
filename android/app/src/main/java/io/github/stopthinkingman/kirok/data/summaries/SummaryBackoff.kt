package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeException

/**
 * Nothing is sent for a summary before [notBeforeMs], whatever wakes the queue. [failures]: retry-needing passes in a
 * row. [setAtMs]: when the bridge last refused, so an older request that ends later does not lift the hold.
 */
data class SummaryHold(val notBeforeMs: Long = 0, val failures: Int = 0, val setAtMs: Long = 0) {
    fun encode(): String = "$notBeforeMs,$failures,$setAtMs"

    companion object {
        fun decode(s: String?): SummaryHold {
            val p = s?.split(',') ?: return SummaryHold()
            return SummaryHold(
                p.getOrNull(0)?.toLongOrNull() ?: return SummaryHold(),
                p.getOrNull(1)?.toIntOrNull() ?: return SummaryHold(),
                p.getOrNull(2)?.toLongOrNull() ?: return SummaryHold(),
            )
        }
    }
}

/** When summaries may be sent again after a failure (pure; the clock is an argument). */
object SummaryBackoff {
    const val BASE_MS = 5 * 60_000L
    /** Own backoff: 5, 10, 20, then 30 minutes. */
    const val MAX_BACKOFF_MS = 30 * 60_000L
    /** The bridge's Retry-After is at most an hour (its hourly limit). */
    const val MAX_HOLD_MS = 60 * 60_000L

    /** The bridge itself (or every AI CLI on it) refuses: the next recording would be refused as well. */
    fun bridgeWide(e: Throwable): Boolean = e is BridgeException.Api &&
        (e.code == BridgeErrorCodes.RATE_LIMITED || e.code == "queue_full" || e.httpCode >= 500)

    fun delayMs(failures: Int): Long = (BASE_MS shl (failures - 1).coerceIn(0, 10)).coerceAtMost(MAX_BACKOFF_MS)

    /** 0 = may send. A hold further away than any we set means the clock was moved back: ignored. */
    fun remainingMs(h: SummaryHold, nowMs: Long): Long = (h.notBeforeMs - nowMs).takeIf { it in 1..MAX_HOLD_MS } ?: 0

    /** [manual]: the user's own tap never lengthens the automatic backoff. */
    fun afterBridgeError(h: SummaryHold, nowMs: Long, retryAfterSec: Long?, manual: Boolean): SummaryHold {
        val failures = if (manual) h.failures.coerceAtLeast(1) else h.failures + 1
        val asked = (retryAfterSec ?: 0).coerceIn(0, MAX_HOLD_MS / 1000) * 1000
        val wait = maxOf(delayMs(failures), asked, remainingMs(h, nowMs))
        return SummaryHold(nowMs + wait, failures, nowMs)
    }

    /** One recording failed or the PC is off: only the retry timer grows, other triggers stay free to try. */
    fun afterOtherRetry(h: SummaryHold, progressed: Boolean): SummaryHold = h.copy(failures = if (progressed) 1 else h.failures + 1)

    fun afterSuccess(h: SummaryHold, startedAtMs: Long): SummaryHold = if (startedAtMs >= h.setAtMs) SummaryHold() else h

    fun afterCleanPass(h: SummaryHold, nowMs: Long): SummaryHold = if (remainingMs(h, nowMs) > 0) h else SummaryHold()
}
