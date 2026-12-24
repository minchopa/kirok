package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.gemini.VocabularyMerger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class GeminiTranscribeClientTest {
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val bodies = CopyOnWriteArrayList<String>()
    private val pollCount = AtomicInteger(0)
    private var interactionFinal: String = COMPLETED
    private var disconnect = false
    private var deletionStatus = 200
    private val chunk = 256 * 1024

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                bodies += request.body.readUtf8()
                val path = request.path.orEmpty()
                return when {
                    request.method == "POST" && path == "/upload/v1beta/files" ->
                        MockResponse().setHeader("X-Goog-Upload-URL", server.url("/upload-session/s1").toString()).setBody("{}")
                    request.method == "POST" && path.startsWith("/upload-session/s1") ->
                        if (request.getHeader("X-Goog-Upload-Command")!!.contains("finalize"))
                            MockResponse().setBody("""{"file":{"name":"files/abc","uri":"https://example.invalid/v1beta/files/abc","mimeType":"audio/mp4","state":"PROCESSING"}}""")
                        else MockResponse().setBody("")
                    request.method == "GET" && path == "/v1beta/files/abc" ->
                        MockResponse().setBody("""{"name":"files/abc","state":"ACTIVE"}""")
                    request.method == "POST" && path == "/v1beta/interactions" ->
                        if (disconnect) MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        else MockResponse().setBody("""{"id":"int-1","status":"in_progress"}""")
                    request.method == "GET" && path == "/v1beta/interactions/int-1" ->
                        if (pollCount.incrementAndGet() < 3) MockResponse().setBody("""{"id":"int-1","status":"in_progress"}""")
                        else MockResponse().setBody(interactionFinal)
                    request.method == "DELETE" && path.startsWith("/v1beta/files/") -> MockResponse().setResponseCode(deletionStatus).setBody("{}")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun client(key: String = "test-key") = GeminiTranscribeClient(
        http = OkHttpClient(),
        apiKey = { key },
        baseUrl = server.url("/").toString(),
        chunkSizeBytes = chunk,
        pollIntervalMs = 5,
        maxPollIntervalMs = 10,
        fileActivePollMs = 5,
    )

    private fun audio(size: Int) = ByteArray(size) { (it % 251).toByte() }.let { bytes ->
        AudioSource("통화 녹음 홍길동_241213_153012.m4a", "audio/mp4", bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    }

    @Test
    fun wrongOrUnknownSizeUploadsTheWholeFileOnce() = runBlocking {
        val sizes = listOf(10, chunk, chunk * 2, chunk * 2 + 10)
        for (real in sizes) for (declared in listOf(0L, -1L, 5L, real - 1L, real + 0L, real + 1L, real + chunk * 3L, chunk.toLong())) {
            requests.clear(); bodies.clear()
            val data = ByteArray(real) { 1 }
            client().uploadFile(AudioSource("a.m4a", "audio/mp4", declared) { ByteArrayInputStream(data) })
            val where = "real $real, declared $declared"
            val start = requests.indexOfLast { it.path == "/upload/v1beta/files" }
            assertEquals(where, "$real", requests[start].getHeader("X-Goog-Upload-Header-Content-Length"))
            val parts = requests.drop(start + 1)
            assertEquals(where, real.toLong(), parts.sumOf { it.bodySize })
            assertEquals("$where: one finalize in all", 1, requests.count { "finalize" in it.getHeader("X-Goog-Upload-Command").orEmpty() })
            assertTrue(where, "finalize" in parts.last().getHeader("X-Goog-Upload-Command")!!)
            assertTrue("$where: every part but the last is a full chunk", parts.dropLast(1).all { it.bodySize == chunk.toLong() })
        }
    }

    @Test
    fun emptyOrChangingAudioIsNeverFinalized() = runBlocking {
        val empty = runCatching { client().uploadFile(AudioSource("a", "audio/mp4", 0) { ByteArrayInputStream(ByteArray(0)) }) }.exceptionOrNull()
        assertTrue("got $empty", empty is GeminiException.FileProcessingFailed)
        assertTrue(requests.isEmpty())
        var size = 10
        val changing = runCatching { client().uploadFile(AudioSource("a", "audio/mp4", 5) { ByteArrayInputStream(ByteArray(size++)) }) }.exceptionOrNull()
        assertTrue("got $changing", changing is GeminiException.Network)
        assertFalse(requests.any { "finalize" in it.getHeader("X-Goog-Upload-Command").orEmpty() })
    }

    /** What the worker gives the Wi-Fi/cellular limit and every engine's length header. */
    @Test
    fun realLengthIsUsedForLimits() {
        val open = { ByteArrayInputStream(ByteArray(300)) }
        assertEquals(300L, AudioSource.lengthOf(0, { -1L }, open))
        assertEquals(300L, AudioSource.lengthOf(20, { throw java.io.IOException() }, open))
        assertEquals(400L, AudioSource.lengthOf(20, { 400L }, open))
        assertEquals(20L, AudioSource.lengthOf(20, { 0L }) { throw java.io.FileNotFoundException() })
        val limit = 100L
        val decision = UploadPolicy.decide(AudioSource.lengthOf(0, { 0L }, open), NetworkRoute.METERED, limit)
        assertTrue("$decision", decision is UploadDecision.WaitForUnmetered)
    }

    @Test
    fun onlyAMissingInteractionIsForgotten() = runBlocking {
        val gone = runCatching { client().resume("no-such", null) }.exceptionOrNull() as GeminiException
        assertTrue(gone.interactionGone)
        assertFalse(gone.retryable)
        assertTrue(gone.messageKo, "비용" in gone.messageKo)
        assertTrue(GeminiException.InteractionFailed("").interactionGone)
        // A 404 from any other call says nothing about a stored job.
        val file = runCatching { client().getFile("files/none") }.exceptionOrNull() as GeminiException
        for (e in listOf(file, GeminiException.Http(429, ""), GeminiException.Http(500, ""), GeminiException.Auth(""), GeminiException.PollTimeout(""))) {
            assertFalse(e.interactionGone)
            assertFalse(e.messageKo, "이전 전사 작업" in e.messageKo)
        }
    }

    @Test fun lostResponseStopsRestartBeforeAnotherPost() = runBlocking {
        disconnect = true
        var row = RecordingEntity(mediaUri = "a", displayName = "a", source = RecordingSource.VOICE,
            sizeBytes = 10, durationMs = 60000, dateAddedSec = 1, state = RecordingState.UPLOADING)
        val listener = object : TranscribeListener {
            override suspend fun onSubmitting() {
                assertFalse(requests.any { it.path == "/v1beta/interactions" })
                row = row.copy(state = RecordingState.TRANSCRIBING)
            }
        }
        repeat(2) {
            if (!TranscribeQueue.submissionUnknown(row)) {
                try {
                    client().transcribe(audio(10), TranscriptionOptions(60000), listener)
                    fail()
                } catch (_: GeminiException.Network) {}
            }
            assertTrue(TranscribeQueue.submissionUnknown(row))
        }
        assertEquals(1, requests.count { it.path == "/v1beta/interactions" })
        assertFalse(TranscribeQueue.submissionUnknown(row.copy(interactionId = "saved")))
    }

    @Test fun onlySuccessfulOrAbsentDeleteClearsName() = runBlocking {
        for (code in listOf(401, 429, 500, 403, 404, 200)) {
            deletionStatus = code
            var cleared = false
            client().resume("int-1", "files/abc", object : TranscribeListener {
                override suspend fun onRemoteFileDeleted(remoteFileName: String) { cleared = true }
            })
            assertEquals("$code", code in listOf(403, 404, 200), cleared)
        }
    }

    private fun bodyOf(method: String, path: String): String =
        bodies[requests.indexOfFirst { it.method == method && it.path == path }]

    @Test
    fun resumableUploadBackgroundPollAndRemoteDelete() = runBlocking {
        val events = mutableListOf<String>()
        val listener = object : TranscribeListener {
            override suspend fun onFileUploaded(remoteFileName: String) { events += "uploaded:$remoteFileName" }
            override suspend fun onInteractionCreated(interactionId: String) {
                events += "created:$interactionId:polls=${pollCount.get()}"
            }
            override suspend fun onRemoteFileDeleted(remoteFileName: String) { events += "deleted:$remoteFileName" }
        }
        val size = chunk * 2 + 1000
        val t = client().transcribe(audio(size), TranscriptionOptions(durationMs = 5 * 60_000, customVocabulary = listOf("홍길동", "갤럭시")), listener)

        // Result parsed with words & speakers
        assertEquals("안녕하세요 반갑습니다", t.text)
        assertEquals(2, t.words.size)
        assertEquals(listOf("1", "2"), t.speakers)
        assertEquals(1500L, t.words[1].startMs)

        // Auth: header only, never a URL query key
        requests.forEach {
            assertEquals("test-key", it.getHeader("x-goog-api-key"))
            assertFalse("key leaked in URL: ${it.path}", it.path!!.contains("key="))
        }

        // Resumable upload: start + 3 chunks with offsets, last one finalizes
        val start = requests.first { it.path == "/upload/v1beta/files" }
        assertEquals("resumable", start.getHeader("X-Goog-Upload-Protocol"))
        assertEquals("start", start.getHeader("X-Goog-Upload-Command"))
        assertEquals(size.toString(), start.getHeader("X-Goog-Upload-Header-Content-Length"))
        assertEquals("audio/mp4", start.getHeader("X-Goog-Upload-Header-Content-Type"))
        val chunks = requests.filter { it.path!!.startsWith("/upload-session/") }
        assertEquals(listOf("upload", "upload", "upload, finalize"), chunks.map { it.getHeader("X-Goog-Upload-Command") })
        assertEquals(listOf("0", "$chunk", "${chunk * 2}"), chunks.map { it.getHeader("X-Goog-Upload-Offset") })
        assertEquals(listOf(chunk.toLong(), chunk.toLong(), 1000L), chunks.map { it.bodySize })

        // Interaction request: background + verbatim + word timestamps + diarization (≤ 15 min) + vocabulary
        val body = Json.parseToJsonElement(bodyOf("POST", "/v1beta/interactions")).jsonObject
        assertEquals("gemini-transcribe-1", body["model"]!!.jsonPrimitive.content)
        assertEquals("true", body["background"]!!.jsonPrimitive.content)
        val cfg = body["generation_config"]!!.jsonObject["transcription_config"]!!.jsonObject
        val mode = cfg["mode"]!!.jsonObject
        assertEquals("verbatim", mode["type"]!!.jsonPrimitive.content)
        assertEquals("word", mode["timestamp_granularities"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("speaker", mode["diarization_mode"]!!.jsonPrimitive.content)
        assertEquals(listOf("홍길동", "갤럭시"), cfg["custom_vocabulary"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("https://example.invalid/v1beta/files/abc",
            body["input"]!!.jsonArray[0].jsonObject["uri"]!!.jsonPrimitive.content)

        // Interaction id persisted before any polling; remote file deleted at the end
        assertEquals(listOf("uploaded:files/abc", "created:int-1:polls=0", "deleted:files/abc"), events)
        assertTrue(requests.any { it.method == "DELETE" && it.path == "/v1beta/files/abc" })
        assertEquals("DELETE", requests.last().method)
    }

    @Test
    fun longAudioOmitsDiarization() = runBlocking {
        client().transcribe(audio(1000), TranscriptionOptions(durationMs = 20 * 60_000))
        val cfg = Json.parseToJsonElement(bodyOf("POST", "/v1beta/interactions")).jsonObject["generation_config"]!!
            .jsonObject["transcription_config"]!!.jsonObject
        assertNull(cfg["mode"]!!.jsonObject["diarization_mode"])
        assertEquals("word", cfg["mode"]!!.jsonObject["timestamp_granularities"]!!.jsonArray.single().jsonPrimitive.content)
        assertNull(cfg["custom_vocabulary"])
        // single chunk upload
        assertEquals(1, requests.count { it.path!!.startsWith("/upload-session/") })
    }

    @Test
    fun boundaryExactlyFifteenMinutesStillDiarizes() {
        assertTrue(TranscriptionOptions(durationMs = 15 * 60_000).diarize)
        assertFalse(TranscriptionOptions(durationMs = 15 * 60_000 + 1).diarize)
    }

    @Test
    fun resumeOnlyPollsAndDeletesStoredFile() = runBlocking {
        val t = client().resume("int-1", "files/abc")
        assertEquals("안녕하세요 반갑습니다", t.text)
        assertTrue("no uploads on resume", requests.none { it.path!!.startsWith("/upload") })
        assertTrue("no new interaction on resume", requests.none { it.method == "POST" })
        assertEquals(3, requests.count { it.path == "/v1beta/interactions/int-1" })
        assertEquals("/v1beta/files/abc", requests.last { it.method == "DELETE" }.path)
    }

    @Test
    fun failedInteractionStillDeletesRemoteFile() = runBlocking {
        interactionFinal = """{"id":"int-1","status":"failed","error":{"message":"audio decode error"}}"""
        try {
            client().transcribe(audio(1000), TranscriptionOptions(durationMs = 60_000))
            fail("expected failure")
        } catch (e: GeminiException.InteractionFailed) {
            assertTrue(e.message!!.contains("audio decode error"))
            assertFalse(e.retryable)
        }
        assertTrue(requests.any { it.method == "DELETE" && it.path == "/v1beta/files/abc" })
    }

    @Test
    fun cancelledMidPollKeepsRemoteFileForResume() = runBlocking {
        interactionFinal = """{"id":"int-1","status":"in_progress"}"""
        var created: String? = null
        val r = withTimeoutOrNull(300) {
            client().transcribe(audio(1000), TranscriptionOptions(durationMs = 60_000), object : TranscribeListener {
                override suspend fun onInteractionCreated(interactionId: String) { created = interactionId }
            })
        }
        assertNull(r)
        assertEquals("int-1", created)
        assertTrue("remote input must survive a cancelled poll", requests.none { it.method == "DELETE" })
    }

    @Test
    fun retryablePollErrorKeepsRemoteFile() = runBlocking {
        interactionFinal = "__503__"
        val base = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val res = base.dispatch(request)
                return if (res.getBody()?.clone()?.readUtf8() == "__503__") MockResponse().setResponseCode(503) else res
            }
        }
        try {
            client().transcribe(audio(1000), TranscriptionOptions(durationMs = 60_000)); fail()
        } catch (e: GeminiException.Http) {
            assertTrue(e.retryable)
        }
        assertTrue(requests.none { it.method == "DELETE" })
        // later resume succeeds and cleans up the stored file
        interactionFinal = COMPLETED
        pollCount.set(10)
        client().resume("int-1", "files/abc")
        assertEquals("/v1beta/files/abc", requests.last { it.method == "DELETE" }.path)
    }

    private fun timeoutClient(): GeminiTranscribeClient {
        var now = 0L
        return GeminiTranscribeClient(
            http = OkHttpClient(), apiKey = { "test-key" }, baseUrl = server.url("/").toString(),
            chunkSizeBytes = chunk, pollIntervalMs = 1, maxPollIntervalMs = 1, fileActivePollMs = 1,
            maxPollDurationMs = 3_000, clock = { now += 1_000; now },
        )
    }

    @Test
    fun pollTimeoutIsTerminalAndDeletesRemoteFile() = runBlocking {
        interactionFinal = """{"id":"int-1","status":"in_progress"}"""
        val deleted = mutableListOf<String>()
        try {
            timeoutClient().transcribe(audio(1000), TranscriptionOptions(durationMs = 60_000), object : TranscribeListener {
                override suspend fun onRemoteFileDeleted(remoteFileName: String) { deleted += remoteFileName }
            })
            fail("expected poll timeout")
        } catch (e: GeminiException.PollTimeout) {
            assertFalse(e.retryable)
        }
        assertTrue(requests.any { it.method == "DELETE" && it.path == "/v1beta/files/abc" })
        assertEquals(listOf("files/abc"), deleted)
    }

    @Test
    fun resumePollTimeoutDeletesStoredFile() = runBlocking {
        interactionFinal = """{"id":"int-1","status":"in_progress"}"""
        try {
            timeoutClient().resume("int-1", "files/abc"); fail()
        } catch (e: GeminiException.PollTimeout) {
            assertFalse(e.retryable)
        }
        assertEquals("/v1beta/files/abc", requests.last { it.method == "DELETE" }.path)
    }

    @Test
    fun resumeCancelledKeepsStoredFile() = runBlocking {
        interactionFinal = """{"id":"int-1","status":"in_progress"}"""
        assertNull(withTimeoutOrNull(200) { client().resume("int-1", "files/abc") })
        assertTrue(requests.none { it.method == "DELETE" })
    }

    @Test
    fun cancelledBeforeInteractionDeletesUpload() = runBlocking {
        val base = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET" && request.path == "/v1beta/files/abc") {
                    requests += request
                    MockResponse().setBody("""{"name":"files/abc","state":"PROCESSING"}""")
                } else base.dispatch(request)
        }
        assertNull(withTimeoutOrNull(300) { client().transcribe(audio(1000), TranscriptionOptions(durationMs = 60_000)) })
        assertTrue(requests.none { it.method == "POST" && it.path == "/v1beta/interactions" })
        assertTrue("upload must be deleted when cancelled before an interaction exists",
            requests.any { it.method == "DELETE" && it.path == "/v1beta/files/abc" })
    }

    @Test
    fun authErrorIsNotRetryable() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(403).setBody("{}")
        }
        try {
            client().transcribe(audio(10), TranscriptionOptions(durationMs = 60_000))
            fail("expected auth error")
        } catch (e: GeminiException.Auth) {
            assertFalse(e.retryable)
        }
    }

    @Test
    fun serverErrorIsRetryable() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
        }
        try {
            client().transcribe(audio(10), TranscriptionOptions(durationMs = 60_000))
            fail("expected error")
        } catch (e: GeminiException.Http) {
            assertTrue(e.retryable)
        }
    }

    @Test
    fun vocabularyMergePutsCounterpartFirstAndCaps() {
        val user = (1..1500).map { "w$it" }
        val merged = VocabularyMerger.merge("홍길동", listOf("홍길동", " 갤럭시 ", "") + user)
        assertEquals(1000, merged.size)
        assertEquals(listOf("홍길동", "갤럭시", "w1"), merged.take(3))
        // phone numbers are not useful vocabulary
        assertEquals(listOf("a"), VocabularyMerger.merge("010-0000-0000", listOf("a")))
    }

    companion object {
        private val COMPLETED = """
            {"id":"int-1","status":"completed",
             "outputs":[{"type":"text","text":"안녕하세요 반갑습니다",
               "annotations":[
                 {"type":"word_info","word_info":{"text":"안녕하세요","start_offset":"0.000s","end_offset":"1.200s","speaker":"1"}},
                 {"type":"word_info","word_info":{"word":"반갑습니다","start_time":1.5,"end_time":2.25,"speaker_label":"2"}}
               ]}]}
        """.trimIndent()
    }
}
