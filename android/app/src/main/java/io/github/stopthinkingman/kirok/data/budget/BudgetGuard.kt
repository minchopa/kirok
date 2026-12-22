package io.github.stopthinkingman.kirok.data.budget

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
     * Wait: too large for a metered network (any unmetered one will do), or the user wants Wi-Fi only and the active
     * route is not Wi-Fi/Ethernet (v3.1 §1.3, v0.10.0).
     * [cause] is last with a default so existing constructions and comparisons keep compiling.
     */
    data class WaitForUnmetered(val sizeBytes: Long, val limitBytes: Long, val cause: Cause = Cause.SIZE_LIMIT) : UploadDecision

    enum class Cause { WIFI_ONLY, SIZE_LIMIT }
}

object UploadPolicy {
    const val DEFAULT_CELLULAR_LIMIT_BYTES = 20L * 1024 * 1024

    /**
     * With [wifiOnly] off only the size limit on metered networks applies (W3). Wi-Fi only is looked at first and lets
     * nothing but [NetworkRoute.WIFI] through: unmetered mobile data (5G/LTE plans) is not Wi-Fi.
     */
    fun decide(sizeBytes: Long, route: NetworkRoute, cellularLimitBytes: Long, wifiOnly: Boolean = false): UploadDecision = when {
        !routeAllowed(route, wifiOnly) -> UploadDecision.WaitForUnmetered(sizeBytes, cellularLimitBytes, UploadDecision.Cause.WIFI_ONLY)
        route == NetworkRoute.METERED && sizeBytes > cellularLimitBytes -> UploadDecision.WaitForUnmetered(sizeBytes, cellularLimitBytes, UploadDecision.Cause.SIZE_LIMIT)
        else -> UploadDecision.Allowed
    }

    /** Text sent to the bridge (summary, polish, Ask): no size limit, only the Wi-Fi-only switch (W2). */
    fun bridgeAllowed(route: NetworkRoute, wifiOnly: Boolean): Boolean = routeAllowed(route, wifiOnly)

    /** The Wi-Fi-only switch alone, whatever is sent or downloaded. */
    fun routeAllowed(route: NetworkRoute, wifiOnly: Boolean): Boolean = !wifiOnly || route == NetworkRoute.WIFI

    /**
     * [routeAllowed] with values read now. The settings read suspends, so the route is read after it: read before, a
     * network change during the wait would be decided with the old route.
     */
    suspend fun routeAllowedNow(wifiOnly: suspend () -> Boolean, route: () -> NetworkRoute): Boolean {
        val only = wifiOnly()
        return routeAllowed(route(), only)
    }

    /** Transfers that never use metered data (original audio to Drive), plus the Wi-Fi-only switch. */
    fun unmeteredAllowed(route: NetworkRoute, wifiOnly: Boolean): Boolean =
        route != NetworkRoute.METERED && routeAllowed(route, wifiOnly)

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
    const val CORRECT_PAUSED = "Wi‑Fi 대기 중 · 연결 후 \"AI 보정(추측) 받기\""

    /** Shown only while still blocked: a stored reason left over after Wi-Fi came back is not shown. */
    fun showsWaiting(wifiOnly: Boolean, routeNow: NetworkRoute) = !UploadPolicy.routeAllowed(routeNow, wifiOnly)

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
}

/**
 * Decisions extracted from the worker bodies (unit-tested). A Wi-Fi wait never arms a retry timer (W4): the only
 * wake-ups are the network-constrained unique works ([WifiKick]).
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

/** What the traffic of this app really goes over right now. */
enum class NetworkRoute {
    /** Unmetered Wi-Fi or Ethernet, directly or under a VPN. The only route "Wi‑Fi에서만" accepts. */
    WIFI,
    /** Unmetered but not Wi-Fi/Ethernet: 5G/LTE on an unlimited plan, a VPN over it, or a VPN whose base is unknown. */
    UNMETERED_OTHER,
    /** Mobile data, tethering (a Wi-Fi marked metered), or unknown. */
    METERED,
}

/** Network rules, pure over plain snapshots ([io.github.stopthinkingman.kirok.util.NetworkGate] takes them). */
object NetworkPolicy {
    /**
     * [validated]: NET_CAPABILITY_VALIDATED — the network really reaches the internet (review P1).
     * A VPN reports the transports of the networks it currently runs on next to its own ([isWifi], [isEthernet],
     * [isCellular]); none of them = the base is unknown.
     */
    data class Net(
        val isVpn: Boolean, val isWifi: Boolean, val notMetered: Boolean, val validated: Boolean = false,
        val isEthernet: Boolean = false, val isCellular: Boolean = false,
    )

    fun route(activeMetered: Boolean, active: Net?, all: List<Net>): NetworkRoute = when {
        onWifi(activeMetered, active, all) -> NetworkRoute.WIFI
        isMetered(activeMetered, active, all) -> NetworkRoute.METERED
        else -> NetworkRoute.UNMETERED_OTHER
    }

    /**
     * Is the *active* route Wi-Fi or Ethernet? A Wi-Fi that is merely connected does not count.
     *  - No VPN: the active network itself is an unmetered Wi-Fi/Ethernet.
     *  - VPN: it reports a Wi-Fi/Ethernet base and no mobile base, and the base network is unmetered and reaches the
     *    internet. The VPN's own metered flag says nothing (VPN apps leave it at "metered" by default). An unknown or
     *    mixed base is refused.
     */
    private fun onWifi(activeMetered: Boolean, active: Net?, all: List<Net>): Boolean {
        if (active == null || active.isCellular || !(active.isWifi || active.isEthernet)) return false
        if (!active.isVpn) return !activeMetered
        val base = all.filter { !it.isVpn && !it.isCellular && (it.isWifi && active.isWifi || it.isEthernet && active.isEthernet) }
        return base.any { it.validated } && base.all { it.notMetered }
    }

    /**
     * v3.1 §5 device note 1, used for the cellular size limit: is the device on a metered network?
     *  - Active network not metered → unmetered (unchanged v3 rule; this function only ever *adds* unmetered cases).
     *  - Active network is a VPN (e.g. Tailscale) reported metered → unmetered when another non-VPN network is Wi-Fi and
     *    NOT_METERED (the VPN rides on that Wi-Fi) and VALIDATED (it reaches the internet). Otherwise metered.
     */
    fun isMetered(activeMetered: Boolean, active: Net?, all: List<Net>): Boolean {
        if (!activeMetered) return false
        if (active == null || !active.isVpn) return true
        // A Wi-Fi without internet (not validated) while the VPN actually rides cellular must stay metered.
        return all.none { !it.isVpn && it.isWifi && it.notMetered && it.validated }
    }
}

/**
 * The network-constrained wake-ups of held work. WorkManager's `UNMETERED` is also met by unmetered mobile data, so work
 * held by "Wi‑Fi에서만" waits for a Wi-Fi/Ethernet transport instead; only the size limit waits for any unmetered network.
 */
object WifiKick {
    enum class Need { WIFI, UNMETERED }

    fun need(wifiOnly: Boolean) = if (wifiOnly) Need.WIFI else Need.UNMETERED

    /**
     * Mirrors WorkScheduler.kickConstraints as WorkManager 2.10 evaluates them while the process lives: would the kick
     * run at once?
     *  - [Need.WIFI] is a NetworkRequest, watched with `registerNetworkCallback`: *any* connected network ([all]) that
     *    matches will do, also a Wi-Fi the traffic does not use (mobile data or a VPN on it is active).
     *  - [Need.UNMETERED] is a network type: only the default network ([active]) counts. The size limit refuses only
     *    while that one is metered, so its kick cannot run into the same refusal.
     */
    fun fires(need: Need, active: NetworkPolicy.Net?, all: List<NetworkPolicy.Net>): Boolean = when (need) {
        Need.UNMETERED -> active != null && active.notMetered
        Need.WIFI -> (all + listOfNotNull(active)).any { it.notMetered && it.validated && (it.isWifi || it.isEthernet) }
    }

    /**
     * The held work was just refused on the current route. When the constraint is already met all the same, an undelayed
     * kick would run, be refused and re-arm in a loop.
     */
    fun delayMs(need: Need, active: NetworkPolicy.Net?, all: List<NetworkPolicy.Net>): Long = if (fires(need, active, all)) RECHECK_MS else 0L

    const val RECHECK_MS = 15 * 60_000L
}
