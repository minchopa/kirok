package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.ui.settings.AutomationLevels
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

class AutomationLevelTest {
    private fun caps(json: String) = BridgeClient.parseCapabilities(Json.parseToJsonElement(json))

    @Test fun onlyABridgeWithAToolOffersIt() {
        assertTrue(caps("""{"automation_level":true}""").automationLevel)
        assertFalse(caps("""{"automation_level":false}""").automationLevel)
        assertFalse(caps("""{"provider_order":true}""").automationLevel)
        assertEquals(listOf(1, 2, 3), AutomationLevels.all.map { it.value })
    }

    @Test fun readsAndSavesTheLevelOfThePc() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"level":2}"""))
            server.enqueue(MockResponse().setBody("""{"level":3}"""))
            server.start()
            val client = BridgeClient(OkHttpClient(), server.url("/").toString(), "tok")
            assertEquals(AutomationLevels.Result(2, null), AutomationLevels.load(client::automationLevel))
            assertEquals(AutomationLevels.Result(3, null), AutomationLevels.save(2, 3, client::setAutomationLevel))
            assertEquals("GET /v1/automation/level", server.takeRequest().let { "${it.method} ${it.path}" })
            val put = server.takeRequest()
            assertEquals("PUT /v1/automation/level", "${put.method} ${put.path}")
            assertEquals("Bearer tok", put.getHeader("Authorization"))
            assertEquals("""{"level":3}""", put.body.readUtf8())
        }
    }

    /** A level that may or may not have been saved is not shown as the chosen one. */
    @Test fun aFailureNeverShowsAWrongLevel() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/").toString()
            val client = BridgeClient(OkHttpClient(), url, "tok")
            for ((code, body) in listOf(502 to """{"error_code":"level_failed"}""", 502 to "", 404 to "", 200 to "{}", 200 to """{"level":0}""", 200 to """{"level":4}""", 200 to """{"level":"3"}""", 200 to """{"level":2.5}""")) {
                repeat(2) { server.enqueue(MockResponse().setResponseCode(code).setBody(body)) }
                for (r in listOf(AutomationLevels.load(client::automationLevel), AutomationLevels.save(2, 3, client::setAutomationLevel))) {
                    assertNull("$code $body", r.level)
                    assertNotNull("$code $body", r.error)
                }
            }
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error_code":"unauthorized"}"""))
            assertEquals(2, AutomationLevels.save(2, 3, client::setAutomationLevel).level)
            val sent = server.requestCount
            val held = AutomationLevels.save(2, 3, BridgeClient(OkHttpClient(), url, "tok", sendAllowed = { false })::setAutomationLevel)
            assertEquals(2, held.level)
            assertTrue("Wi‑Fi" in held.error!!)
            assertEquals(sent, server.requestCount)
        }
    }
}
