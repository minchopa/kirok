package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.RequestFormats
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

/** The three request formats: what is sent, when the next one is tried, and that it stays one upload and one charge. */
class GeminiRequestFormatTest {
    private val server = MockWebServer()
    private val bytes = ByteArray(1000) { it.toByte() }
    private val audio = AudioSource("audio.m4a", "audio/mp4", bytes.size.toLong(), open = { ByteArrayInputStream(bytes) })
    private val estimate = BudgetGuard().estimateMicros(60_000)
    private val vocab = TranscriptionOptions(60_000, customVocabulary = listOf("키록", "용어집"))
    private val plain = TranscriptionOptions(60_000)

    /** Transcription configs received, in order. */
    private val sent = CopyOnWriteArrayList<JsonObject>()
    private val uris = CopyOnWriteArrayList<String>()
    @Volatile private var uploads = 0
    @Volatile private var deletes = 0
    @Volatile private var created = 0
    /** Status for a format; 200 creates the interaction, [LOST] drops the connection. */
    @Volatile private var answer: (format: String, key: String?) -> Int = { _, _ -> 200 }

    private val logged = CopyOnWriteArrayList<String>()
    private var formats = RequestFormats { logged += it }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val json = MockResponse().setBody("{}")
                return when {
                    path == "/upload/v1beta/files" -> json.setHeader("X-Goog-Upload-URL", server.url("/session").toString())
                    path == "/session" -> MockResponse().setBody("""{"file":${file("files/f${++uploads}")}}""")
                    path.startsWith("/v1beta/files/") -> { if (request.method == "DELETE") deletes++; json }
                    path == "/v1beta/interactions" -> {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val config = body["generation_config"]!!.jsonObject["transcription_config"]!!.jsonObject
                        sent += config
                        uris += body["input"].toString()
                        when (val code = answer(formatOf(config), request.getHeader("x-goog-api-key"))) {
                            200 -> MockResponse().setBody("""{"id":"int-${++created}","status":"in_progress"}""")
                            LOST -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                            else -> MockResponse().setResponseCode(code).setBody("""{"error":{"message":"${formatOf(config)} refused"}}""")
                        }
                    }
                    else -> MockResponse().setBody("""{"status":"completed","outputs":[{"type":"text","text":"안녕하세요"}]}""")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun file(name: String) = """{"name":"$name","uri":"https://example.invalid/$name","state":"ACTIVE"}"""

    private fun formatOf(config: JsonObject) = when {
        config["mode"] is JsonPrimitive -> "REQ_FLAT"
        "custom_vocabulary" in config -> "REQ_NESTED_VOCAB"
        else -> "REQ_NESTED"
    }

    /** As in the app: a new client for every recording, the formats shared. */
    private fun client(key: String = "good", gate: SendGate = SendGate.OPEN) = GeminiTranscribeClient(
        OkHttpClient(), { key }, server.url("/").toString(), pollIntervalMs = 1, maxPollIntervalMs = 2, fileActivePollMs = 1,
        gate = gate, formats = formats,
    )

    /** Ledger around one transcription, as the worker books it. */
    private inner class Booked : TranscribeListener {
        val costs = BudgetLedgerTest.FakeStore()
        private val ledger = BudgetLedger(costs)
        var createdCalls = 0
        override suspend fun onInteractionCreated(interactionId: String) {
            createdCalls++
            ledger.confirm(1, interactionId, 60_000, estimate, 1_765_000_000_000L)
        }
    }

    private fun reset() { sent.clear(); uris.clear(); logged.clear(); uploads = 0; deletes = 0; created = 0 }
    private fun tried() = sent.map(::formatOf)

    @Test fun eachFormatAsSent() = runBlocking {
        answer = { f, _ -> if (f == "REQ_FLAT") 200 else 400 }
        client().transcribe(audio, vocab)
        assertEquals(
            listOf(
                """{"mode":{"type":"verbatim","timestamp_granularities":["word"],"diarization_mode":"speaker"},"language_codes":["ko-KR"],"custom_vocabulary":["키록","용어집"]}""",
                """{"mode":{"type":"verbatim","timestamp_granularities":["word"],"diarization_mode":"speaker"},"language_codes":["ko-KR"]}""",
                // Byte for byte what v0.10.1 sent.
                """{"mode":"verbatim","timestamp_granularities":["word"],"diarization_mode":"speaker","language_codes":["ko-KR"],"custom_vocabulary":["키록","용어집"]}""",
            ),
            sent.map { it.toString() },
        )
        reset(); formats = RequestFormats()
        client().transcribe(audio, TranscriptionOptions(20 * 60_000L))
        assertEquals("""{"mode":{"type":"verbatim","timestamp_granularities":["word"]},"language_codes":["ko-KR"]}""", sent.first().toString())
    }

    @Test fun oneUploadOneInteractionOneChargeWhicheverFormatWorks() = runBlocking {
        val all = listOf("REQ_NESTED_VOCAB", "REQ_NESTED", "REQ_FLAT")
        for (options in listOf(vocab, plain)) {
            val order = if (options === vocab) all else all.drop(1)
            for (works in order) {
                reset(); formats = RequestFormats { logged += it }
                answer = { f, _ -> if (f == works) 200 else 400 }
                val booked = Booked()
                assertEquals("안녕하세요", client().transcribe(audio, options, booked).text)
                assertEquals(works, order.take(order.indexOf(works) + 1), tried())
                assertEquals("$works: same file every time", 1, uris.distinct().size)
                assertEquals("$works: uploads", 1, uploads)
                assertEquals("$works: interactions", 1, created)
                assertEquals("$works: marked", 1, booked.createdCalls)
                assertEquals("$works: charged", listOf("int-1" to estimate), booked.costs.rows.map { it.interactionId to it.costMicros })
                assertEquals("$works: only the code is logged", listOf(works), logged.toList())
                assertEquals("$works: file deleted once", 1, deletes)
            }
        }
    }

    @Test fun nothingButA400LeadsToTheNextFormat() = runBlocking {
        for (code in listOf(401, 403, 404, 408, 413, 429, 500, 503, LOST)) for (step in listOf("REQ_NESTED_VOCAB", "REQ_NESTED")) {
            reset(); formats = RequestFormats { logged += it }
            answer = { f, _ -> if (f == step) code else 400 }
            val booked = Booked()
            val e = runCatching { client().transcribe(audio, vocab, booked) }.exceptionOrNull()
            val where = "$code at $step: $e"
            when (code) {
                LOST -> assertTrue(where, e is GeminiException.Network)
                401, 403 -> assertTrue(where, e is GeminiException.Auth)
                else -> assertTrue(where, e is GeminiException.Http && e.code == code)
            }
            // OkHttp itself repeats a 408 once; that is the same format, never the next.
            assertEquals(where, step, tried().last())
            assertEquals(where, 0, booked.createdCalls)
            assertTrue(where, booked.costs.rows.isEmpty() && logged.isEmpty())
        }
    }

    @Test fun whenEveryFormatIsRefusedTheErrorIsThatOfTheOldRequest() = runBlocking {
        answer = { _, _ -> 400 }
        val booked = Booked()
        val e = runCatching { client().transcribe(audio, vocab, booked) }.exceptionOrNull() as GeminiException.Http
        assertEquals(400, e.code)
        assertTrue(e.message!!, "REQ_FLAT refused" in e.message!!)
        assertFalse(e.retryable)
        assertEquals("오디오 파일을 처리할 수 없습니다(손상 또는 미지원 형식).", e.messageKo)
        assertEquals("the upload is removed as before", 1, deletes)
        assertEquals(1, uploads)
        assertEquals(0, booked.createdCalls)
        assertTrue(logged.isEmpty())
    }

    @Test fun aRefusedFormatIsSkippedOnceALaterOneWorked() = runBlocking {
        answer = { f, _ -> if (f == "REQ_FLAT") 200 else 400 }
        client().transcribe(audio, vocab)
        reset()
        client().transcribe(audio, vocab)
        client().transcribe(audio, plain)
        assertEquals(listOf("REQ_FLAT", "REQ_FLAT"), tried())
        // Another model is asked from the start.
        reset()
        GeminiTranscribeClient(OkHttpClient(), { "good" }, server.url("/").toString(), model = "other", pollIntervalMs = 1, formats = formats)
            .transcribe(audio, plain)
        assertEquals(listOf("REQ_NESTED", "REQ_FLAT"), tried())
    }

    @Test fun aWrongKeyIsNotRememberedAsAWrongFormat() = runBlocking {
        answer = { _, key -> if (key == "good") 200 else 400 }
        assertTrue(runCatching { client(key = "bad").transcribe(audio, vocab) }.isFailure)
        assertEquals(3, sent.size)
        reset()
        client(key = "good").transcribe(audio, vocab)
        assertEquals(listOf("REQ_NESTED_VOCAB"), tried())
    }

    @Test fun aRefusedVocabularyDoesNotBlockRequestsWithoutOne() = runBlocking {
        answer = { f, _ -> if (f == "REQ_NESTED_VOCAB") 400 else 200 }
        client().transcribe(audio, vocab)
        assertEquals(listOf("REQ_NESTED_VOCAB", "REQ_NESTED"), tried())
        reset()
        client().transcribe(audio, plain)
        client().transcribe(audio, vocab)
        assertEquals(listOf("REQ_NESTED", "REQ_NESTED"), tried())
    }

    /** One word too many must not cost every later recording its vocabulary. */
    @Test fun otherWordsAreTriedAgainUntilSeveralWereRefused() = runBlocking {
        fun words(w: String) = vocab.copy(customVocabulary = listOf(w))
        answer = { f, _ -> if (f == "REQ_NESTED_VOCAB") 400 else 200 }
        client().transcribe(audio, words("가"))
        answer = { _, _ -> 200 }; reset()
        client().transcribe(audio, words("나")); client().transcribe(audio, words("가"))
        assertEquals(listOf("REQ_NESTED_VOCAB", "REQ_NESTED"), tried())
        answer = { f, _ -> if (f == "REQ_NESTED_VOCAB") 400 else 200 }
        client().transcribe(audio, words("다")); client().transcribe(audio, words("라")); reset()
        client().transcribe(audio, words("마"))
        assertEquals("the format itself", listOf("REQ_NESTED"), tried())
    }

    @Test fun wifiIsAskedBeforeEveryFormat() = runBlocking {
        for (allowed in 0..2) {
            reset(); formats = RequestFormats()
            answer = { _, _ -> 400 }
            // Wi-Fi goes away once [allowed] requests were answered.
            val gate = SendGate { sent.size < allowed || uploads == 0 }
            var deleted = false
            val e = runCatching {
                client(gate = gate).transcribe(audio, vocab, object : TranscribeListener {
                    override suspend fun onRemoteFileDeleted(remoteFileName: String) { deleted = true }
                })
            }.exceptionOrNull()
            assertTrue("$allowed: $e", e is WifiOnlyHoldException)
            assertEquals("$allowed", allowed, sent.size)
            assertFalse("$allowed: the upload is kept for the next run", deleted)
        }
    }

    @Test fun cancellingStopsBeforeTheNextFormat() = runBlocking {
        lateinit var job: Job
        answer = { _, _ -> job.cancel(); 400 }
        val booked = Booked()
        val e = supervisorScope {
            val run = async(start = kotlinx.coroutines.CoroutineStart.LAZY) { client().transcribe(audio, vocab, booked) }
            job = run
            runCatching { run.await() }.exceptionOrNull()
        }
        assertTrue("$e", e is CancellationException)
        assertEquals(1, sent.size)
        assertEquals(0, booked.createdCalls)
        assertEquals(1, deletes)
    }

    /** Cancelled while the refusal is being read, when no call is waiting that would notice. */
    @Test fun cancellingWhileTheRefusalIsReadStopsToo() = runBlocking {
        lateinit var job: Job
        answer = { _, _ -> 400 }
        var asked = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.proceed(chain.request())
            if (r.code != 400) return@addInterceptor r
            val body = r.body!!
            val source = object : okio.ForwardingSource(body.source()) {
                override fun read(sink: okio.Buffer, byteCount: Long): Long { job.cancel(); return super.read(sink, byteCount) }
            }
            r.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
        }.build()
        val gate = SendGate { if (job.isCancelled) asked++; true }
        val client = GeminiTranscribeClient(http, { "good" }, server.url("/").toString(), fileActivePollMs = 1, gate = gate, formats = formats)
        var back = 0
        val e = supervisorScope {
            val run = async(start = kotlinx.coroutines.CoroutineStart.LAZY) { client.transcribe(audio, vocab, object : TranscribeListener { override suspend fun onNotSubmitted() { back++ } }) }
            job = run
            runCatching { run.await() }.exceptionOrNull()
        }
        assertEquals("refused, so not a lost answer for the next run", 1, back)
        assertTrue("$e", e is CancellationException)
        assertEquals("the next format is not even prepared", 0, asked)
        assertEquals(1, sent.size)
        assertEquals(1, deletes)
    }

    @Test fun codesAreAllThatIsLogged() = runBlocking {
        client().transcribe(audio, vocab)
        client().transcribe(audio, plain)
        assertEquals(listOf("REQ_NESTED_VOCAB", "REQ_NESTED"), logged.toList())
        assertNull(logged.firstOrNull { "키록" in it || "http" in it || "good" in it })
    }

    private companion object { const val LOST = -1 }
}
