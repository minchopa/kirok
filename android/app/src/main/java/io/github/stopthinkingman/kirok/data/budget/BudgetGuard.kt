package io.github.stopthinkingman.kirok.data.budget

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Money is tracked in micro-USD (1 USD = 1_000_000) to avoid floating point drift. */
object Money {
    const val MICROS_PER_USD = 1_000_000L
    fun usdToMicros(usd: Double): Long = Math.round(usd * MICROS_PER_USD)
    fun format(micros: Long): String = "$" + String.format(java.util.Locale.US, "%.2f", micros / MICROS_PER_USD.toDouble())
}

sealed interface BudgetDecision {
    data class Allowed(val estimateMicros: Long, val remainingAfterMicros: Long) : BudgetDecision
    data class Exceeded(val estimateMicros: Long, val spentMicros: Long, val budgetMicros: Long) : BudgetDecision {
        val messageKo: String
            get() = "이번 달 전사 예산(${Money.format(budgetMicros)})을 초과합니다. " +
                "사용 ${Money.format(spentMicros)} + 예상 ${Money.format(estimateMicros)}. 설정에서 예산을 올리거나 다음 달까지 기다려 주세요."
    }
}

/**
 * Pre-flight cost guard for Gemini transcription.
 * Price default: about $0.0032 per audio minute (= 3,200 micro-USD/min).
 */
class BudgetGuard(
    val microsPerMinute: Long = DEFAULT_MICROS_PER_MINUTE,
    private val rateForDuration: (Long) -> Long = { microsPerMinute },
) {

    fun estimateMicros(durationMs: Long): Long {
        if (durationMs <= 0) return 0
        // Round up to the next whole second, then pro-rate per minute (ceil).
        val seconds = (durationMs + 999) / 1000
        return (seconds * rateForDuration(durationMs) + 59) / 60
    }

    fun check(durationMs: Long, spentThisMonthMicros: Long, monthlyBudgetMicros: Long): BudgetDecision {
        val estimate = estimateMicros(durationMs)
        return if (rateForDuration(durationMs) > 0 && spentThisMonthMicros + estimate > monthlyBudgetMicros) {
            BudgetDecision.Exceeded(estimate, spentThisMonthMicros, monthlyBudgetMicros)
        } else {
            BudgetDecision.Allowed(estimate, monthlyBudgetMicros - spentThisMonthMicros - estimate)
        }
    }

    companion object {
        const val DEFAULT_MICROS_PER_MINUTE = 3_200L
        val DEFAULT_MONTHLY_BUDGET_MICROS = Money.usdToMicros(10.0)
        private val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")

        fun monthKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            MONTH.format(Instant.ofEpochMilli(epochMs).atZone(zone))
    }
}

sealed interface UploadDecision {
    data object Allowed : UploadDecision
    /**
     * Wait for an unmetered (Wi-Fi) network: too large for cellular, or the user wants Wi-Fi only (v3.1 §1.3).
     * [cause] is last with a default so existing constructions and comparisons keep compiling.
     */
    data class WaitForUnmetered(val sizeBytes: Long, val limitBytes: Long, val cause: Cause = Cause.SIZE_LIMIT) : UploadDecision

    enum class Cause { WIFI_ONLY, SIZE_LIMIT }
}

object UploadPolicy {
    const val DEFAULT_CELLULAR_LIMIT_BYTES = 20L * 1024 * 1024

    /** With [wifiOnly] off the result is exactly v3's (W3). Wi-Fi only is looked at first. */
    fun decide(sizeBytes: Long, isMetered: Boolean, cellularLimitBytes: Long, wifiOnly: Boolean = false): UploadDecision = when {
        !isMetered -> UploadDecision.Allowed
        wifiOnly -> UploadDecision.WaitForUnmetered(sizeBytes, cellularLimitBytes, UploadDecision.Cause.WIFI_ONLY)
        sizeBytes > cellularLimitBytes -> UploadDecision.WaitForUnmetered(sizeBytes, cellularLimitBytes, UploadDecision.Cause.SIZE_LIMIT)
        else -> UploadDecision.Allowed
    }

    /** Text sent to the bridge (summary, polish, Ask): no size limit, only the Wi-Fi-only switch (W2). */
    fun bridgeAllowed(isMetered: Boolean, wifiOnly: Boolean): Boolean = !(isMetered && wifiOnly)

    /** Row reason of a held upload, per cause (SIZE_LIMIT keeps the v3 wording). */
    fun holdReason(d: UploadDecision.WaitForUnmetered): String = when (d.cause) {
        UploadDecision.Cause.WIFI_ONLY -> WifiWait.REASON
        UploadDecision.Cause.SIZE_LIMIT ->
            "Wi‑Fi 연결 시 업로드합니다 (${d.sizeBytes / 1_048_576}MB > 셀룰러 한도 ${d.limitBytes / 1_048_576}MB)"
    }
}

/** v3.1 §1.5–1.6: user-facing Wi-Fi-only wording and when the waiting state is shown. */
object WifiWait {
    const val REASON = "Wi‑Fi 대기 중 · Wi‑Fi에 연결되면 자동으로 시작합니다"
    const val LABEL = "Wi‑Fi 대기 중"
    const val QUEUED_SNACK = "Wi‑Fi에 연결되면 시작합니다"
    const val ASK_BLOCKED = "Wi‑Fi에서만 실행이 켜져 있어요 · Wi‑Fi 연결 후 다시 보내 주세요"
    const val POLISH_PAUSED = "Wi‑Fi 대기 중 · 연결 후 \"이어서 정리하기\""

    /** Shown only while still blocked: a stored reason left over after Wi-Fi came back is not shown. */
    fun showsWaiting(wifiOnly: Boolean, meteredNow: Boolean) = wifiOnly && meteredNow

    private val SUMMARY_WAIT = setOf(RecordingState.TRANSCRIBED, RecordingState.SUMMARY_PENDING)

    /**
     * The status line of a recording (home card, detail strip). The summary worker writes nothing to a held row, so the
     * waiting label is computed here; the stored transcription reason is only shown while it is still true.
     */
    fun displayReason(state: RecordingState, reason: String?, showsWaiting: Boolean): String? = when {
        reason == REASON -> if (showsWaiting) REASON else "대기"
        showsWaiting && state in SUMMARY_WAIT -> LABEL
        else -> reason
    }

    /** Home "Wi‑Fi 대기 중 N개": uploads that would be held now + recordings whose summary would be held now. */
    fun waitingCount(rows: List<RecordingEntity>): Int = rows.count { r ->
        r.deletedAtMs == null && (
            (r.state in TRANSCRIBE_WAIT && r.transcriptText == null && r.interactionId == null) ||
                (r.state in SUMMARY_WAIT && r.transcriptText != null)
            )
    }

    private val TRANSCRIBE_WAIT = setOf(RecordingState.QUEUED, RecordingState.RETRYING)
}

/**
 * Decisions extracted from the worker bodies (unit-tested). A Wi-Fi wait never arms a retry timer (W4): the only
 * wake-ups are the two UNMETERED-constrained unique works (KEEP).
 */
object NetworkHold {
    enum class Wake { TRANSCRIBE_RETRY, TRANSCRIBE_WIFI, SUMMARY_RETRY, SUMMARY_WIFI }

    /** After one transcription pass: [deferred] = some item held for Wi-Fi; [nextRetryDelayMs] = earliest RETRYING due. */
    fun afterTranscribePass(deferred: Boolean, nextRetryDelayMs: Long?): Set<Wake> = buildSet {
        if (nextRetryDelayMs != null) add(Wake.TRANSCRIBE_RETRY)
        if (deferred) add(Wake.TRANSCRIBE_WIFI)
    }

    /** After one summary pass: a pure Wi-Fi wait wakes only on Wi-Fi (no 5-minute spin). */
    fun afterSummaryPass(retryLater: Boolean, wifiWait: Boolean): Set<Wake> = buildSet {
        if (retryLater && !wifiWait) add(Wake.SUMMARY_RETRY)
        if (wifiWait) add(Wake.SUMMARY_WIFI)
    }
}

/**
 * v3.1 §5 device note 1: is the device on a metered network? Pure, over plain snapshots.
 *  - Active network not metered → unmetered (unchanged v3 rule; this function only ever *adds* unmetered cases).
 *  - Active network is a VPN (e.g. Tailscale) reported metered → unmetered when another non-VPN network is Wi-Fi and
 *    NOT_METERED (the VPN rides on that Wi-Fi) and VALIDATED (it reaches the internet). Otherwise metered.
 */
object NetworkPolicy {
    /** [validated]: NET_CAPABILITY_VALIDATED — the network really reaches the internet (red-team P1). */
    data class Net(val isVpn: Boolean, val isWifi: Boolean, val notMetered: Boolean, val validated: Boolean = false)

    fun isMetered(activeMetered: Boolean, active: Net?, all: List<Net>): Boolean {
        if (!activeMetered) return false
        if (active == null || !active.isVpn) return true
        // A Wi-Fi without internet (not validated) while the VPN actually rides cellular must stay metered.
        return all.none { !it.isVpn && it.isWifi && it.notMetered && it.validated }
    }
}
