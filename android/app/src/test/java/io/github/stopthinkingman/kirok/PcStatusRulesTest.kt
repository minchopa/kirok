package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.ProviderStatus
import io.github.stopthinkingman.kirok.ui.settings.PcStatusRules
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcStatusRulesTest {
    private val order = listOf("agy", "claude", "codex")

    @Test fun sinksWithoutALabelAreNeverNamed() {
        assertEquals(PcStatusRules.SINKS_OFF, PcStatusRules.sinksLine(emptyList()))
        assertEquals("PC가 요약을 Markdown, Notion에 자동 저장 중", PcStatusRules.sinksLine(listOf("markdown", "notion")))
        // "other" from a 0.7.2 bridge, the name itself from an older one.
        for (other in listOf("other", "hindsight", "Hindsight", "something-new")) {
            assertEquals("PC에 설정한 다른 도구에 자동 저장 중", PcStatusRules.sinksLine(listOf(other)))
            val mixed = PcStatusRules.sinksLine(listOf("markdown", other))
            assertEquals("PC가 요약을 Markdown 등에 자동 저장 중", mixed)
            val note = PcStatusRules.sinksNote(listOf("markdown", other))!!
            assertTrue(note, "외부 AI" in note)
            assertFalse(note, other in note)
        }
        assertNull(PcStatusRules.sinksNote(listOf("markdown", "notion")))
        assertNull(PcStatusRules.sinksNote(emptyList()))
    }

    @Test fun movesOnePlaceAndStopsAtTheEnds() {
        assertEquals(listOf("claude", "agy", "codex"), PcStatusRules.moved(order, "claude", up = true))
        assertEquals(listOf("agy", "codex", "claude"), PcStatusRules.moved(order, "claude", up = false))
        assertNull(PcStatusRules.moved(order, "agy", up = true))
        assertNull(PcStatusRules.moved(order, "codex", up = false))
        assertNull(PcStatusRules.moved(order, "unknown", up = false))
    }

    @Test fun arrowsNeedABridgeThatSavesTheOrder() {
        assertTrue(PcStatusRules.canReorder(true, order))
        assertFalse(PcStatusRules.canReorder(true, listOf("agy")))
        assertFalse(PcStatusRules.canReorder(false, order))
        assertFalse(BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"correct":true}""")).providerOrder)
        assertTrue(BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"provider_order":true}""")).providerOrder)
        assertTrue("PC 설정 파일에서만" in PcStatusRules.footer(canReorder = false))
        assertTrue("여기서 바꿀 수 있고" in PcStatusRules.footer(canReorder = true))
    }

    @Test fun showsTheClisInTheOrderTheyAreTried() {
        val list = listOf("agy", "claude", "codex").map { ProviderStatus(it) }
        assertEquals(listOf("codex", "agy", "claude"), PcStatusRules.sorted(list, listOf("codex", "agy")).map { it.name })
    }

    @Test fun successShowsWhatTheBridgeSaved() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"fallback_order":["codex","agy","claude"]}"""))
            server.start()
            val client = BridgeClient(OkHttpClient(), server.url("/").toString(), "tok")
            val r = PcStatusRules.saveOrder(order, listOf("agy", "codex", "claude"), client::setProviderOrder)
            assertEquals(PcStatusRules.OrderResult(listOf("codex", "agy", "claude"), null), r)
            val sent = server.takeRequest()
            assertEquals("PUT /v1/providers/order", "${sent.method} ${sent.path}")
            assertEquals("Bearer tok", sent.getHeader("Authorization"))
            assertEquals("""{"fallback_order":["agy","codex","claude"]}""", sent.body.readUtf8())
        }
    }

    @Test fun failureKeepsTheOldOrderAndSaysWhy() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/").toString()
            suspend fun save(client: BridgeClient) = PcStatusRules.saveOrder(order, order.reversed(), client::setProviderOrder)
            val seen = mutableSetOf<String>()
            for ((code, body) in listOf(
                409 to """{"error_code":"config_changed"}""", 500 to """{"error_code":"save_failed"}""",
                400 to """{"error_code":"bad_order"}""", 401 to """{"error_code":"unauthorized"}""", 200 to "{}",
            )) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                val r = save(BridgeClient(OkHttpClient(), url, "tok"))
                assertEquals("$code", order, r.order)
                assertNotNull("$code", r.error)
                seen += r.error!!
            }
            assertEquals(4, seen.size)
            // Wi-Fi only: nothing is sent, and the message says so.
            val before = server.requestCount
            val held = save(BridgeClient(OkHttpClient(), url, "tok", sendAllowed = { false }))
            assertEquals(order, held.order)
            assertEquals(PcStatusRules.orderError(BridgeException.WifiOnlyHold()), held.error)
            assertTrue(held.error!!, "Wi‑Fi" in held.error!!)
            assertEquals(before, server.requestCount)
        }
    }
}
