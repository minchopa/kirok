package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.bridge.BridgeHealth
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus
import io.github.stopthinkingman.kirok.ui.common.bridgeBadge
import io.github.stopthinkingman.kirok.ui.common.bridgeDetails
import io.github.stopthinkingman.kirok.ui.common.pairingError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeGuideTest {
    @Test fun distinguishesLegacyEnvelopeFromInvalidInput() {
        assertEquals(R.string.bridge_old, pairingError("""{"type": "galaxy-transcribe-bridge"}"""))
        assertEquals(R.string.bridge_invalid, pairingError("not json"))
        assertEquals(R.string.bridge_invalid, pairingError("""{"type":{}}"""))
    }

    @Test fun badgeOnlyListsAvailableProvidersOnHealthyBridge() {
        val ready = ProviderStatus("agy", installed = true)
        val health = BridgeHealth(true, null, listOf(
            ready, ready.copy(name = "claude"), ready.copy(name = "codex"),
            ready.copy(name = "disabled", enabled = false),
            ready.copy(name = "missing", installed = false),
            ready.copy(name = "broken", message = "version check failed"),
            ready.copy(name = "signed-out", loggedIn = false),
        ))
        assertEquals("연결 완료 (Antigravity(Gemini) · Claude · Codex 사용 가능)", bridgeBadge(health))
        assertNull(bridgeBadge(health.copy(ok = false)))
        assertEquals("연결 완료", bridgeBadge(health.copy(providers = emptyList())))
    }

    @Test fun theConnectionTestNamesTheToolsWithoutTheirVersions() {
        val h = BridgeHealth(true, "0.9.0", listOf(
            ProviderStatus("claude", installed = true, loggedIn = true, version = "2.1.358 (Claude Code)"),
            ProviderStatus("agy", installed = true, loggedIn = false, version = "1.4.0"),
        ), fallbackOrder = listOf("agy", "claude", "codex"))
        val text = bridgeDetails(h)
        assertEquals(listOf(
            "브리지 상태 · v0.9.0",
            "• Claude: 설치됨 · 로그인됨",
            "• Antigravity(Gemini): 설치됨 · 로그인 필요",
            "PC 기본 순서: Antigravity(Gemini) → Claude → Codex",
        ), text.lines().take(4))
    }
}
