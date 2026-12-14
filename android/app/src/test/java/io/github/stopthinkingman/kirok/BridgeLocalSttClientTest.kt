package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class BridgeLocalSttClientTest {
    private fun MockWebServer.client() = BridgeLocalSttClient(OkHttpClient(), url("/").toString(), "tok-123")
    private fun health(enabled: Boolean) = MockResponse().setBody("""{"capabilities":{"transcribe":$enabled}}""")

    @Test fun local() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(health(true))
            server.enqueue(MockResponse().setBody("""{"text":"hello","words":[{"word":"hello","start":0.1,"end":0.3,"speaker":1}]}"""))
            val listener = Submission()
            val result = server.client().transcribe(sampleAudio, TranscriptionOptions(500), listener)
            assertTrue(listener.ref!!.startsWith("br:"))
            assertFalse(result.diarized)
            assertEquals(300L, result.words.single().endMs)
            assertEquals("/v1/health", server.takeRequest().path)
            val request = server.takeRequest()
            assertEquals("/v1/transcribe", request.path)
            assertEquals("Bearer tok-123", request.getHeader("Authorization"))
            val body = request.body.readUtf8()
            assertPrivateUpload(request, body)
            assertTrue(body.contains("name=\"file\""))
            assertTrue(body.contains(listener.ref!!.removePrefix("br:")))
        }
    }

    @Test fun disabled() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(health(false))
            server.enqueue(health(true))
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"transcribe_disabled"}}"""))
            repeat(2) {
                val e = runCatching { server.client().transcribe(sampleAudio, TranscriptionOptions(500), Submission()) }.exceptionOrNull() as EngineException
                assertTrue(e.retryable)
                assertEquals(LOCAL_DISABLED, e.messageKo)
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun resume() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"status":"done","transcript":{"text":"hello","words":[{"text":"hello","start_ms":1,"end_ms":2}]}}"""))
            assertEquals(2L, server.client().resume("br:test", null, Submission()).words.single().endMs)
            assertEquals("/v1/transcribe/test", server.takeRequest().path)
        }
    }

    @Test fun missingJobRepostsSameIdThenPollsAndDeletes() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setBody("""{"capabilities":{"transcribe":true,"transcribe_engine":"nano"}}"""))
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"id":"same","status":"queued"}"""))
            server.enqueue(MockResponse().setBody("""{"status":"done","transcript":{"text":"done"}}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            val client = server.client()
            val listener = Submission()
            val missing = runCatching { client.resume("br:same", null, listener) }.exceptionOrNull()
            assertTrue(missing is BridgeLocalSttClient.MissingJob)
            val result = client.submit("same", sampleAudio, TranscriptionOptions(500), listener)
            assertEquals("br:same", listener.ref)
            assertEquals("done", result.text)
            client.deleteRemote("br:same")
            assertEquals("/v1/transcribe/same", server.takeRequest().path)
            assertEquals("/v1/health", server.takeRequest().path)
            val payload = server.takeRequest().body.readUtf8()
            assertTrue(payload.contains("idempotency_key") && payload.contains("same") && payload.contains("name=\"audio\""))
            assertEquals("/v1/transcribe/same", server.takeRequest().path)
            assertEquals("DELETE", server.takeRequest().method)
        }
    }
}
