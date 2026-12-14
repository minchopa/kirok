package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.NetworkPolicy
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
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
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, false, limit, false))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(large, false, limit, false))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, false, limit, true))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(large, false, limit, true))
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(small, true, limit, false))
        assertEquals(UploadDecision.WaitForUnmetered(large, limit, UploadDecision.Cause.SIZE_LIMIT), UploadPolicy.decide(large, true, limit, false))
        // Wi-Fi only is looked at first, whatever the size.
        assertEquals(UploadDecision.WaitForUnmetered(small, limit, UploadDecision.Cause.WIFI_ONLY), UploadPolicy.decide(small, true, limit, true))
        assertEquals(UploadDecision.WaitForUnmetered(large, limit, UploadDecision.Cause.WIFI_ONLY), UploadPolicy.decide(large, true, limit, true))
    }

    @Test fun offIsExactlyV3() {
        for (size in listOf(0L, small, limit, limit + 1, large)) for (metered in listOf(true, false)) {
            val v3 = if (!metered || size <= limit) UploadDecision.Allowed else UploadDecision.WaitForUnmetered(size, limit)
            assertEquals(v3, UploadPolicy.decide(size, metered, limit))
            assertEquals(v3, UploadPolicy.decide(size, metered, limit, wifiOnly = false))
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
        assertTrue(UploadPolicy.bridgeAllowed(isMetered = false, wifiOnly = false))
        assertTrue(UploadPolicy.bridgeAllowed(isMetered = false, wifiOnly = true))
        assertTrue(UploadPolicy.bridgeAllowed(isMetered = true, wifiOnly = false))
        assertFalse(UploadPolicy.bridgeAllowed(isMetered = true, wifiOnly = true))
    }

    @Test fun waitingIsShownOnlyWhileStillBlocked() {
        assertTrue(WifiWait.showsWaiting(wifiOnly = true, meteredNow = true))
        assertFalse(WifiWait.showsWaiting(wifiOnly = true, meteredNow = false))
        assertFalse(WifiWait.showsWaiting(wifiOnly = false, meteredNow = true))
        assertFalse(WifiWait.showsWaiting(wifiOnly = false, meteredNow = false))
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

    @Test fun activeUnmeteredIsAlwaysWifi() {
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
        // Red-team P1: a Wi-Fi without internet (not VALIDATED) while the VPN rides cellular stays metered.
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
}
