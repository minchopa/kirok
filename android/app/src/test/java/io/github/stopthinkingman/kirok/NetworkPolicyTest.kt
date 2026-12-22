package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.NetworkPolicy
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute.METERED
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute.UNMETERED_OTHER
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute.WIFI
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.budget.WifiKick
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v3.1 §1.3 / §5: Wi-Fi-only decision table, bridge gate, waiting display and the VPN-over-Wi-Fi rule. */
class NetworkPolicyTest {
    private val limit = 20L * 1024 * 1024
    private val small = 1L * 1024 * 1024
    private val large = 30L * 1024 * 1024

    @Test fun decideTruthTableAllEightCells() {
        // metered × wifiOnly × over the cellular limit
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, WIFI, limit, false))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(large, WIFI, limit, false))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, WIFI, limit, true))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(large, WIFI, limit, true))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, METERED, limit, false))
        assertEquals(UploadDecision.WaitForUnmetered(large, limit, UploadDecision.Cause.SIZE_LIMIT), UploadPolicy.decide(large, METERED, limit, false))
        // Wi-Fi only is looked at first, whatever the size.
        assertEquals(UploadDecision.WaitForUnmetered(small, limit, UploadDecision.Cause.WIFI_ONLY), UploadPolicy.decide(small, METERED, limit, true))
        assertEquals(UploadDecision.WaitForUnmetered(large, limit, UploadDecision.Cause.WIFI_ONLY), UploadPolicy.decide(large, METERED, limit, true))
        // Unmetered mobile: no size limit, but never for Wi-Fi only.
        for (size in listOf(small, large)) {
            assertEquals(UploadDecision.Allowed, UploadPolicy.decide(size, UNMETERED_OTHER, limit, false))
            assertEquals(UploadDecision.WaitForUnmetered(size, limit, UploadDecision.Cause.WIFI_ONLY), UploadPolicy.decide(size, UNMETERED_OTHER, limit, true))
        }
    }

    @Test fun offIsExactlyV3() {
        for (size in listOf(0L, small, limit, limit + 1, large)) for (route in NetworkRoute.entries) {
            val v3 = if (route != METERED || size <= limit) UploadDecision.Allowed else UploadDecision.WaitForUnmetered(size, limit)
            assertEquals(v3, UploadPolicy.decide(size, route, limit))
            assertEquals(v3, UploadPolicy.decide(size, route, limit, wifiOnly = false))
        }
        // The default cause keeps v3's two-argument construction equal.
        assertEquals(UploadDecision.WaitForUnmetered(1, 2), UploadDecision.WaitForUnmetered(1, 2, UploadDecision.Cause.SIZE_LIMIT))
        assertFalse(AppSettings().wifiOnly)
    }

    @Test fun holdReasonPerCause() {
        assertEquals(WifiWait.REASON, UploadPolicy.holdReason(UploadDecision.WaitForUnmetered(small, limit, UploadDecision.Cause.WIFI_ONLY)))
        assertEquals("Wi‑Fi 연결 시 업로드합니다 (30MB > 셀룰러 한도 20MB)", UploadPolicy.holdReason(UploadDecision.WaitForUnmetered(large, limit)))
    }

    @Test fun bridgeAllowedFourCells() {
        assertTrue(UploadPolicy.bridgeAllowed(route = WIFI, wifiOnly = false))
        assertTrue(UploadPolicy.bridgeAllowed(route = WIFI, wifiOnly = true))
        assertTrue(UploadPolicy.bridgeAllowed(route = METERED, wifiOnly = false))
        assertFalse(UploadPolicy.bridgeAllowed(route = METERED, wifiOnly = true))
        assertTrue(UploadPolicy.bridgeAllowed(route = UNMETERED_OTHER, wifiOnly = false))
        assertFalse(UploadPolicy.bridgeAllowed(route = UNMETERED_OTHER, wifiOnly = true))
    }

    @Test fun waitingIsShownOnlyWhileStillBlocked() {
        assertTrue(WifiWait.showsWaiting(wifiOnly = true, routeNow = METERED))
        assertFalse(WifiWait.showsWaiting(wifiOnly = true, routeNow = WIFI))
        assertTrue(WifiWait.showsWaiting(wifiOnly = true, routeNow = UNMETERED_OTHER))
        assertFalse(WifiWait.showsWaiting(wifiOnly = false, routeNow = METERED))
        assertFalse(WifiWait.showsWaiting(wifiOnly = false, routeNow = WIFI))
        // A stored reason left after Wi-Fi came back reads as plain "대기".
        assertEquals(WifiWait.REASON, WifiWait.displayReason(RecordingState.QUEUED, WifiWait.REASON, showsWaiting = true))
        assertEquals("대기", WifiWait.displayReason(RecordingState.QUEUED, WifiWait.REASON, showsWaiting = false))
        // The summary worker writes nothing: the label is computed.
        assertEquals(WifiWait.LABEL, WifiWait.displayReason(RecordingState.SUMMARY_PENDING, "요약 대기 중", showsWaiting = true))
        assertEquals("요약 대기 중", WifiWait.displayReason(RecordingState.SUMMARY_PENDING, "요약 대기 중", showsWaiting = false))
        assertEquals("다른 이유", WifiWait.displayReason(RecordingState.NEEDS_ACTION, "다른 이유", showsWaiting = true))
    }

    private val wifi = NetworkPolicy.Net(isVpn = false, isWifi = true, notMetered = true, validated = true)
    private val noInternetWifi = NetworkPolicy.Net(isVpn = false, isWifi = true, notMetered = true, validated = false)
    private val meteredWifi = NetworkPolicy.Net(isVpn = false, isWifi = true, notMetered = false)
    private val cell = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = false)
    private val ethernet = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = true)
    private val vpn = NetworkPolicy.Net(isVpn = true, isWifi = false, notMetered = false)

    @Test fun activeUnmeteredIsNeverMetered() {
        assertFalse(NetworkPolicy.isMetered(activeMetered = false, active = wifi, all = listOf(wifi)))
        assertFalse(NetworkPolicy.isMetered(activeMetered = false, active = vpn, all = listOf(vpn, cell)))
        assertFalse(NetworkPolicy.isMetered(activeMetered = false, active = null, all = emptyList()))
    }

    @Test fun vpnOverUnmeteredWifiCountsAsWifi() {
        // Tailscale reported metered on top of home Wi-Fi.
        assertFalse(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, wifi)))
        assertFalse(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, cell, wifi)))
    }

    @Test fun vpnWithoutUnmeteredWifiStaysMetered() {
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, cell)))
        // A phone hotspot (metered Wi-Fi) is mobile data.
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, meteredWifi)))
        // Another VPN that claims Wi-Fi does not count.
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, NetworkPolicy.Net(true, true, true, true))))
        // Review P1: a Wi-Fi without internet (not VALIDATED) while the VPN rides cellular stays metered.
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, noInternetWifi, cell)))
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, noInternetWifi)))
        // Ethernet under a VPN is outside this rule (the active-metered value decides, as in v3).
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = vpn, all = listOf(vpn, ethernet)))
    }

    @Test fun nonVpnActiveMeteredIsNeverOverridden() {
        // Only adds unmetered cases for a VPN: cellular with Wi-Fi in range but not active stays metered.
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = cell, all = listOf(cell, wifi)))
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = meteredWifi, all = listOf(meteredWifi)))
        assertTrue(NetworkPolicy.isMetered(activeMetered = true, active = null, all = listOf(wifi)))
    }

    // ---- v0.10.0: "Wi‑Fi에서만" = the active route is Wi-Fi/Ethernet

    private val lan = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = true, validated = true, isEthernet = true)
    private val lte = NetworkPolicy.Net(isVpn = false, isWifi = false, notMetered = false, validated = true, isCellular = true)
    private val unlimited5g = lte.copy(notMetered = true)
    private val tether = wifi.copy(notMetered = false)
    private fun vpnOn(wifi: Boolean = false, lan: Boolean = false, cell: Boolean = false, notMetered: Boolean = false) =
        NetworkPolicy.Net(isVpn = true, isWifi = wifi, notMetered = notMetered, validated = true, isEthernet = lan, isCellular = cell)
    private fun route(active: NetworkPolicy.Net?, vararg others: NetworkPolicy.Net) =
        NetworkPolicy.route(activeMetered = active?.notMetered != true, active = active, all = listOfNotNull(active) + others)

    @Test fun wifiAndEthernetAreWifiRoutes() {
        assertEquals(WIFI, route(wifi))
        assertEquals(WIFI, route(wifi, unlimited5g))
        assertEquals(WIFI, route(lan))
        assertEquals(WIFI, route(lan, lte))
    }

    @Test fun unmeteredMobileIsNotWifi() {
        assertEquals(UNMETERED_OTHER, route(unlimited5g))
        // Wi-Fi connected next to it but not the active route.
        assertEquals(UNMETERED_OTHER, route(unlimited5g, wifi))
        assertEquals(METERED, route(lte))
        assertEquals(METERED, route(lte, wifi))
        assertEquals(METERED, route(null))
        // Another unmetered link (e.g. Bluetooth) is not Wi-Fi either.
        assertEquals(UNMETERED_OTHER, route(ethernet))
    }

    @Test fun meteredWifiIsNotWifi() {
        // A hotspot, or a Wi-Fi the user marked metered.
        assertEquals(METERED, route(tether))
        assertEquals(METERED, route(vpnOn(wifi = true), tether))
        assertFalse(NetworkRoute.WIFI == route(vpnOn(wifi = true, notMetered = true), tether))
    }

    @Test fun vpnFollowsTheNetworkItRunsOn() {
        for (nm in listOf(false, true)) { // VPN apps rarely set the flag: it must not matter
            assertEquals(WIFI, route(vpnOn(wifi = true, notMetered = nm), wifi))
            assertEquals(WIFI, route(vpnOn(wifi = true, notMetered = nm), wifi, unlimited5g))
            assertEquals(WIFI, route(vpnOn(lan = true, notMetered = nm), lan))
            // Wi-Fi is connected, the VPN runs on mobile data.
            assertFalse(WIFI == route(vpnOn(cell = true, notMetered = nm), wifi, unlimited5g))
            assertFalse(WIFI == route(vpnOn(cell = true, notMetered = nm), unlimited5g))
            // Base unknown or mixed: refused.
            assertFalse(WIFI == route(vpnOn(notMetered = nm), wifi))
            assertFalse(WIFI == route(vpnOn(wifi = true, cell = true, notMetered = nm), wifi, lte))
            assertFalse(WIFI == route(vpnOn(wifi = true, notMetered = nm)))
            assertFalse(WIFI == route(vpnOn(wifi = true, notMetered = nm), noInternetWifi, lte))
        }
    }

    private fun kickDelay(need: WifiKick.Need, active: NetworkPolicy.Net?, vararg others: NetworkPolicy.Net) =
        WifiKick.delayMs(need, active, listOfNotNull(active) + others)

    @Test fun workHeldOffWifiStartsAtOnceWhenWifiComes() {
        val need = WifiKick.need(wifiOnly = true)
        assertEquals(WifiKick.Need.WIFI, need)
        // No connected network meets the constraint: armed without delay.
        for (held in listOf(unlimited5g, lte, vpnOn(cell = true), vpnOn(cell = true, notMetered = true), vpnOn(notMetered = true), null)) {
            assertFalse(UploadPolicy.bridgeAllowed(route(held), wifiOnly = true))
            assertEquals("$held", 0L, kickDelay(need, held))
            assertEquals("$held + mobile", 0L, kickDelay(need, held, unlimited5g, lte))
            // A hotspot or a Wi-Fi without internet does not meet it either; it would once it does.
            assertEquals("$held + unusable Wi-Fi", 0L, kickDelay(need, held, tether, noInternetWifi))
        }
        for (up in listOf(wifi, lan, vpnOn(wifi = true, notMetered = true))) assertTrue(WifiKick.fires(need, up, listOf(up)))
    }

    /** WorkManager matches any connected network, so a Wi-Fi beside the active route would run the kick at once. */
    @Test fun workRefusedBesideAConnectedWifiIsLookedAtLaterNotInALoop() {
        val need = WifiKick.Need.WIFI
        val routes = listOf(
            vpnOn(cell = true), vpnOn(cell = true, notMetered = true), // VPN on mobile data
            unlimited5g, lte, // mobile data is active
            vpnOn(), vpnOn(notMetered = true), // VPN on an unknown base
            vpnOn(wifi = true, cell = true), vpnOn(wifi = true, cell = true, notMetered = true), // mixed base
        )
        for (active in routes) for (up in listOf(wifi, lan)) {
            assertFalse("$active", UploadPolicy.bridgeAllowed(route(active, up), wifiOnly = true))
            assertEquals("$active", WifiKick.RECHECK_MS, kickDelay(need, active, up))
            assertEquals("$active", WifiKick.RECHECK_MS, kickDelay(need, active, unlimited5g, up))
        }
    }

    /** The size limit waits for the default network itself: whenever it refuses, that constraint is not met. */
    @Test fun sizeLimitKickNeverMeetsTheRefusalThatArmedIt() {
        val need = WifiKick.need(wifiOnly = false)
        assertEquals(WifiKick.Need.UNMETERED, need)
        val nets = listOf(wifi, lan, lte, unlimited5g, tether, noInternetWifi, vpnOn(), vpnOn(cell = true), vpnOn(wifi = true), vpnOn(wifi = true, cell = true))
        var refused = 0
        for (active in nets + nets.map { it.copy(notMetered = true) }) for (other in nets) {
            if (UploadPolicy.decide(large, route(active, other), limit, wifiOnly = false) == UploadDecision.Allowed) continue
            refused++
            assertEquals("$active + $other", 0L, kickDelay(need, active, other))
        }
        assertTrue(refused > 0)
        assertTrue(WifiKick.fires(need, unlimited5g, listOf(unlimited5g)))
    }
}
