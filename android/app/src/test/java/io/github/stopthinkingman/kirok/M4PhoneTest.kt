package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M4PhoneTest {
    @Test fun summaryRequestCarriesRecordingIdAndNoSink() {
        val json = Json { encodeDefaults = true; explicitNulls = false }
        val req = SummaryRequest(
            idempotencyKey = "k", provider = "", fallbackOrder = emptyList(), template = "call",
            transcript = "text", meta = SummaryMeta(titleHint = "t", folderType = "call"),
            recordingId = "abc123", noSink = true,
        )
        val body = json.encodeToJsonElement(SummaryRequest.serializer(), req).jsonObject
        assertEquals("abc123", body["recording_id"]!!.jsonPrimitive.content)
        assertTrue(body["no_sink"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test fun capabilitiesExposeSinksAndHealthProviderFields() = runBlocking {
        val caps = BridgeClient.parseCapabilities(Json.parseToJsonElement(
            """{"templates":["auto","call","meeting","lecture","memo"],"sinks":["markdown","hindsight","notion"],"backup":false}"""
        ))
        assertEquals(listOf("markdown", "hindsight", "notion"), caps.sinks)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"ok":true,"providers":{"claude":{"name":"claude","installed":true,"enabled":true,"logged_in":true,"version":"2.0","last_ok_at":"2026-12-17T10:00:00Z","last_error":"provider execution failed"},"codex":{"name":"codex","installed":true,"enabled":true,"logged_in":false,"last_error":"not logged in"}},"fallback_order":["claude","codex"],"capabilities":{"sinks":["markdown"]}}"""
            ))
            server.start()
            val h = BridgeClient(OkHttpClient(), server.url("/").toString(), "tok").health()
            assertEquals(2, h.providers.size)
            val claude = h.providers.first { it.name == "claude" }
            assertTrue(claude.loggedIn == true)
            assertEquals("2026-12-17T10:00:00Z", claude.lastOkAt)
            assertEquals("provider execution failed", claude.lastError)
            val codex = h.providers.first { it.name == "codex" }
            assertTrue(codex.loggedIn == false)
            assertEquals("not logged in", codex.message)
            assertEquals(listOf("markdown"), h.capabilities.sinks)
        }
    }

    @Test fun deliverToSinksPostsFlattenedRequestWithResult() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"queued":1}"""))
            server.start()
            val client = BridgeClient(OkHttpClient(), server.url("/").toString(), "tok")
            val req = SummaryRequest(
                idempotencyKey = "k2", provider = "claude", fallbackOrder = emptyList(), template = "call",
                transcript = "hello", meta = SummaryMeta(titleHint = "t", folderType = "call"),
                recordingId = "rec1", noSink = false,
            )
            client.deliverToSinks(req, Json.parseToJsonElement("""{"title":"t","type":"call","summary":"s"}"""))
            val post = server.takeRequest()
            assertEquals("/v1/sinks/deliver", post.path)
            assertEquals("Bearer tok", post.getHeader("Authorization"))
            val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
            assertEquals("rec1", body["recording_id"]!!.jsonPrimitive.content)
            assertEquals("call", body["template"]!!.jsonPrimitive.content)
            assertEquals("t", body["result"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        }
    }
}
