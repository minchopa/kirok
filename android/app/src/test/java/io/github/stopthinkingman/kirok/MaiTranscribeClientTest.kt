package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

internal val sampleAudio = AudioSource("통화 녹음 010-1234-5678.wav", "audio/wav", 3) { "abc".byteInputStream() }
internal class Submission : TranscribeListener {
    var ref: String? = null
    var submitting = false
    override suspend fun onSubmitting() { submitting = true }
    override suspend fun onInteractionCreated(interactionId: String) {
        check(submitting)
        ref = interactionId
    }
}

class MaiTranscribeClientTest {
    private fun MockWebServer.client(azure: Boolean = false) = MaiTranscribeClient(
        OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER,
        "https://speech.cognitiveservices.azure.com", AudioPreparer(File(".")), url("/").toString().trimEnd('/')
    )
    private val options = TranscriptionOptions(5000, (1..1001).map { "term-$it" })

    @Test fun router() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"안녕","usage":{"cost":0.0123},"words":[{"word":"안녕","start":0.1236,"end":1.3,"speaker":2}]}"""))
            val listener = Submission()
            val t = server.client().transcribe(sampleAudio, options, listener)
            assertTrue(listener.ref!!.startsWith("mai:"))
            assertEquals("안녕", t.text)
            assertEquals(12300L, t.usageMicros)
            assertEquals(124L, t.words.single().startMs)
            assertEquals("speaker_2", t.words.single().speaker)
            val req = server.takeRequest()
            assertEquals("/api/v1/audio/transcriptions", req.path)
            assertEquals("Bearer tok-123", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertPrivateUpload(req, body)
            listOf("name=\"file\"", "microsoft/mai-transcribe-2.5", "verbose_json", "timestamp_granularities[]", "diarize", "keyterms[]", "term-1000")
                .forEach { assertTrue(it, body.contains(it)) }
            assertFalse(body.contains("term-1001"))
        }
    }

    @Test fun azure() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"combinedPhrases":[{"text":"one two"}],"phrases":[{"speaker":3,"words":[{"text":"one","offsetMilliseconds":20,"durationMilliseconds":50}]},{"text":"two","offsetMilliseconds":90,"durationMilliseconds":30}]}"""))
            val t = server.client(true).transcribe(sampleAudio, options, Submission())
            assertEquals("one two", t.text)
            assertEquals(70L, t.words.first().endMs)
            assertEquals("speaker_3", t.words.first().speaker)
            assertEquals("two", t.words.last().text)
            val req = server.takeRequest()
            assertEquals("/speechtotext/transcriptions:transcribe?api-version=2025-10-15", req.path)
            assertEquals("tok-123", req.getHeader("Ocp-Apim-Subscription-Key"))
            val body = req.body.readUtf8()
            assertPrivateUpload(req, body)
            listOf("definition", "MAI-Transcribe-2.5", "timestamps", "diarization", "phraseList", "name=\"audio\"")
                .forEach { assertTrue(body.contains(it)) }
        }
    }

    @Test fun failures() = runBlocking {
        MockWebServer().use { server ->
            val listener = Submission()
            val client = server.client()
            val tooLong = runCatching { client.transcribe(sampleAudio, TranscriptionOptions(MAI_MAX_MS + 1), listener) }.exceptionOrNull()
            assertEquals(MAI_TOO_LONG, tooLong?.message)
            assertNull(listener.ref)
            assertEquals(0, server.requestCount)
            for (code in listOf(400,401,402,403,404,413,429,502,500)) {
                server.enqueue(MockResponse().setResponseCode(code))
                val e = runCatching { client.transcribe(sampleAudio, TranscriptionOptions(5000), Submission()) }.exceptionOrNull() as EngineException
                assertEquals(if (code == 500 || code == 502) Billing.UNKNOWN else Billing.NOT_BILLED, e.billing)
                assertEquals(code == 429, e.retryable)
            }
            val e = runCatching { client.resume("mai:x", null, Submission()) }.exceptionOrNull() as EngineException
            assertEquals(Billing.UNKNOWN, e.billing)
        }
    }

    @Test fun commitBeforePostAndKeepChargeOnLostResponse() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val store = BudgetLedgerTest.FakeStore()
            val ledger = io.github.stopthinkingman.kirok.data.budget.BudgetLedger(store)
            ledger.reserve(1, 60000, 10000, 1, 1667)
            val listener = object : TranscribeListener {
                override suspend fun onInteractionCreated(interactionId: String) {
                    assertEquals(0, server.requestCount)
                    ledger.confirm(1, interactionId, 60000, 1667, 1)
                }
            }
            val failure = runCatching { server.client().transcribe(sampleAudio, TranscriptionOptions(60000), listener) }
                .exceptionOrNull() as EngineException
            assertEquals(Billing.UNKNOWN, failure.billing)
            assertFalse(failure.retryable)
            assertEquals(1, server.requestCount)
            assertTrue(store.rows.single().interactionId!!.startsWith("mai:"))
            assertEquals(1667L, store.rows.single().costMicros)
        }
    }
    @Test fun ambiguous502KeepsConfirmedChargeForManualReview() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(502))
            val store = BudgetLedgerTest.FakeStore()
            val ledger = io.github.stopthinkingman.kirok.data.budget.BudgetLedger(store)
            ledger.reserve(1, 60000, 10000, 1, 1667)
            val listener = object : TranscribeListener {
                override suspend fun onInteractionCreated(interactionId: String) {
                    ledger.confirm(1, interactionId, 60000, 1667, 1)
                }
            }
            val failure = runCatching { server.client().transcribe(sampleAudio, TranscriptionOptions(60000), listener) }
                .exceptionOrNull() as EngineException
            assertEquals(Billing.UNKNOWN, failure.billing)
            assertFalse(failure.retryable)
            assertEquals(TranscribeQueue.LOST_RESPONSE, failure.message)
            assertEquals(1, server.requestCount)
            val row = store.rows.single()
            assertTrue(row.interactionId!!.startsWith("mai:"))
            assertEquals(1667L, row.costMicros)
        }
    }

}

internal fun assertPrivateUpload(request: RecordedRequest, body: String) {
    assertFalse("010-1234-5678" in request.headers.toString() + body)
    assertFalse(sampleAudio.displayName in request.headers.toString() + body)
    assertTrue("filename=\"audio.wav\"" in body)
}
