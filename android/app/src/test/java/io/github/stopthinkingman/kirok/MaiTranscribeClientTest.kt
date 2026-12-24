package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.stt.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal val sampleAudio = AudioSource("통화 녹음 010-0000-0000.wav", "audio/wav", 3) { "abc".byteInputStream() }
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

    /** One the server has closed since would look like a lost answer, though nothing had arrived there. */
    @Test fun everyRequestHasAConnectionOfItsOwn() = runBlocking {
        MockWebServer().use { server ->
            val client = server.client()
            repeat(3) { n ->
                server.enqueue(if (n == 1) MockResponse().setResponseCode(520) else MockResponse().setBody("{\"text\":\"네\"}"))
                runCatching { client.transcribe(sampleAudio, options, Submission()) }
                assertEquals("request $n", 0, server.takeRequest().sequenceNumber)
            }
        }
    }

    private suspend fun failure(base: String, http: OkHttpClient = OkHttpClient(), audio: AudioSource = sampleAudio, readMs: Long = 20_000, writeMs: Long = 20_000): EngineException {
        val sent = Submission()
        val client = MaiTranscribeClient(http, "tok-123", MaiProvider.OPENROUTER, "", AudioPreparer(File(".")), base, readTimeoutMs = readMs, writeTimeoutMs = writeMs)
        val e = withTimeout(15_000) { runCatching { client.transcribe(audio, options, sent) }.exceptionOrNull() } as EngineException
        assertNotNull("written down before", sent.ref)
        return e
    }

    private fun assertNotSent(what: String, e: EngineException) =
        assertEquals(what, listOf("MAI 서버에 연결할 수 없습니다.", true, Billing.NOT_BILLED), listOf(e.messageKo, e.retryable, e.billing))
    private fun assertLost(what: String, e: EngineException) =
        assertEquals(what, listOf(MaiErrors.LOST, false, Billing.UNKNOWN), listOf(e.messageKo, e.retryable, e.billing))

    /** [serve] with every connection, until the test is over. */
    private inline fun <T> plainServer(crossinline serve: (Socket) -> Unit, use: (ServerSocket) -> T): T {
        val taken = java.util.Collections.synchronizedList(mutableListOf<Socket>())
        return ServerSocket().use { server ->
            server.receiveBufferSize = 4096
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            thread(isDaemon = true) { runCatching { while (true) server.accept().let { taken += it; serve(it) } } }
            try { use(server) } finally { taken.toList().forEach { it.close() } }
        }
    }

    private fun ServerSocket.at(scheme: String) = "$scheme://127.0.0.1:$localPort"

    @Test fun tooLateForAConnectionIsNotALostAnswer() = runBlocking {
        // Nobody takes the connections, and the queue for them is full.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { full ->
            val waiting = mutableListOf<Socket>()
            try {
                val stuck = (1..50).any {
                    val s = Socket().also { waiting += it }
                    try { s.connect(full.localSocketAddress, 200); false } catch (_: SocketTimeoutException) { true }
                }
                assertTrue("the queue is full", stuck)
                val http = OkHttpClient.Builder().connectTimeout(300, TimeUnit.MILLISECONDS).build()
                assertNotSent("connect", failure(full.at("http"), http))
            } finally { waiting.forEach { it.close() } }
        }
    }

    @Test fun aHandshakeThatDoesNotEndIsNotALostAnswer() = runBlocking {
        val hello = AtomicInteger()
        plainServer({ if (it.getInputStream().read() == 22) hello.incrementAndGet() }) { assertNotSent("silent", failure(it.at("https"), readMs = 500)) }
        assertEquals("the handshake had begun", 1, hello.get())
        plainServer({ it.getInputStream().read(); it.close() }) { assertNotSent("closed", failure(it.at("https"))) }
    }

    @Test fun onceItHasBegunToLeaveATimeoutIsALostAnswer() = runBlocking {
        val first = AtomicInteger()
        val big = AudioSource("a.wav", "audio/wav", 12L * 1024 * 1024) { ByteArray(12 * 1024 * 1024).inputStream() }
        plainServer({ first.set(it.getInputStream().read()) }) { assertLost("while the body is sent", failure(it.at("http"), audio = big, writeMs = 500)) }
        assertEquals("something had arrived", 'P'.code, first.get())
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            assertLost("after it", failure(server.url("/").toString().trimEnd('/'), readMs = 500))
            assertEquals(1, server.requestCount)
        }
        // Closed by the server before it has read anything: it may be that it did.
        plainServer({ it.close() }) { assertLost("closed at once", failure(it.at("http"))) }
    }

    /** Every part of the request, against openrouter.ai/openapi.json and its speech-to-text guide (read 2026-12-24). */
    @Test fun onlyWhatOpenRouterDocuments() = runBlocking {
        MockWebServer().use { server ->
            suspend fun parts(o: TranscriptionOptions): List<Triple<String, String?, String>> {
                server.enqueue(MockResponse().setBody("{\"text\":\"네\"}"))
                server.client().transcribe(sampleAudio, o, Submission())
                val req = server.takeRequest()
                val type = req.getHeader("Content-Type")!!
                assertTrue(type, type.startsWith("multipart/form-data; boundary="))
                return req.body.readUtf8().split("--" + type.substringAfter("boundary=")).drop(1).dropLast(1).map { p ->
                    val (head, value) = p.removePrefix("\r\n").split("\r\n\r\n", limit = 2)
                    Triple(Regex("name=\"([^\"]*)\"").find(head)!!.groupValues[1], Regex("filename=\"([^\"]*)\"").find(head)?.groupValues?.get(1), value.removeSuffix("\r\n"))
                }
            }
            val fixed = listOf(Triple("model", null, "microsoft/mai-transcribe-2.5"), Triple("response_format", null, "verbose_json"), Triple("timestamp_granularities[]", null, "word"))
            val file = Triple("file", "audio.wav", "abc")
            assertEquals(fixed + Triple("diarize", null, "true") + file, parts(TranscriptionOptions(5000)))
            assertEquals("left out, not false", fixed + file, parts(TranscriptionOptions(16 * 60_000L, diarizeMaxMs = 15 * 60_000L)))
            // One part each, and none longer than the 100 characters the reference allows.
            val terms = listOf("키록", "가".repeat(100), "나".repeat(101), "용어, 집")
            assertEquals(listOf(terms[0], terms[1], terms[3]), parts(TranscriptionOptions(5000, terms)).filter { it.first == "keyterms[]" }.map { it.third })
        }
    }

    /** An Ogg-Opus file of 20 ms packets, all in one page that says it ends at [first]. As in the file that was refused, a page that starts at 0 is not the last. */
    private fun ogg(first: Long): ByteArray {
        val good = java.io.ByteArrayOutputStream().also { o ->
            OggOpusWriter(o, 312, 16_000, 7).apply { repeat(4) { packet(ByteArray(60) { i -> if (i == 0) 0x48 else 1 }) } }.finish(3 * 960L)
        }.toByteArray()
        val at = 47 + 27 + 1 + 23 // behind OpusHead and OpusTags
        OggOpus.le(good).putLong(at + 6, first).putInt(at + 22, 0)
        if (first == 0L) good[at + 5] = 0
        val page = good.copyOfRange(at, good.size)
        OggOpus.le(good).putInt(at + 22, OggOpus.crc(page))
        return good
    }

    /** A shared Ogg file goes out as it is; one that the servers cannot read is converted, and when that fails nothing goes out. */
    @Test fun aBrokenOggIsNeverSent() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mai").toFile()
        try {
            MockWebServer().use { server ->
                fun client(azure: Boolean) = MaiTranscribeClient(OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER,
                    "https://speech.cognitiveservices.azure.com", AudioPreparer(dir), server.url("/").toString().trimEnd('/'))
                fun source(b: ByteArray, mime: String = "audio/ogg") = AudioSource("a.ogg", mime, b.size.toLong()) { b.inputStream() }
                val good = ogg(3 * 960L + 312)
                for (azure in listOf(false, true)) {
                    server.enqueue(MockResponse().setBody(if (azure) """{"combinedPhrases":[{"text":"네"}],"phrases":[]}""" else "{\"text\":\"네\"}"))
                    client(azure).transcribe(source(good), TranscriptionOptions(5000), Submission())
                    val sent = server.takeRequest().body.readByteString()
                    assertTrue("byte for byte", sent.indexOf(good) > 0)
                }
                // On the JVM there is no encoder: the conversion that has to follow cannot succeed.
                for (azure in listOf(false, true)) for (mime in listOf("audio/ogg", "audio/opus")) for (b in listOf(ogg(0), ogg(48_000), good.copyOf(90))) {
                    val listener = Submission()
                    val e = runCatching { client(azure).transcribe(source(b, mime), TranscriptionOptions(5000), listener) }.exceptionOrNull()
                    assertTrue("$e", e is EngineException && !e.retryable && e.billing == Billing.NOT_BILLED)
                    assertFalse("nothing was begun", listener.submitting)
                    assertNull(listener.ref)
                }
                assertEquals("requests", 2, server.requestCount)
                assertEquals("no copy stays", emptyList<File>(), dir.walk().filter { it.isFile }.toList())
            }
        } finally { dir.deleteRecursively() }
    }

    /** A shared Ogg file with the broken positions is converted, and the new file is what goes out. */
    @Test fun aBrokenOggIsConvertedAndSent() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mai").toFile()
        try {
            MockWebServer().use { server ->
                val broken = ogg(0)
                val good = ogg(3 * 960L + 312)
                for (azure in listOf(false, true)) for (mime in listOf("audio/ogg", "audio/opus")) {
                    var converted = 0
                    val preparer = AudioPreparer(dir) { from, to -> converted++; assertArrayEquals(broken, from.readBytes()); to.writeBytes(good); 960 }
                    val c = MaiTranscribeClient(OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER,
                        "https://speech.cognitiveservices.azure.com", preparer, server.url("/").toString().trimEnd('/'))
                    server.enqueue(MockResponse().setBody(if (azure) """{"combinedPhrases":[{"text":"네"}],"phrases":[]}""" else "{\"text\":\"네\"}"))
                    assertEquals("네", c.transcribe(AudioSource("a.ogg", mime, broken.size.toLong()) { broken.inputStream() }, TranscriptionOptions(5000), Submission()).text)
                    val sent = server.takeRequest().body.readByteString()
                    assertTrue("the new file", sent.indexOf(good) > 0)
                    assertEquals("not the broken one", -1, sent.indexOf(broken))
                    assertEquals(1, converted)
                }
                assertEquals("requests", 4, server.requestCount)
                assertEquals("no copy stays", emptyList<File>(), dir.walk().filter { it.isFile }.toList())
            }
        } finally { dir.deleteRecursively() }
    }

    /** The conversion gave something the check does not let through: no request, no charge, and words that say so. */
    @Test fun whatTheCheckRefusesIsNotSent() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mai").toFile()
        try {
            MockWebServer().use { server ->
                val m4a = AudioSource("a.m4a", "audio/mp4", 3) { "abc".byteInputStream() }
                suspend fun run(samples: Long, file: ByteArray): Pair<Throwable?, Submission> {
                    val listener = Submission()
                    val preparer = AudioPreparer(dir) { _, out -> out.writeBytes(file); samples }
                    val c = MaiTranscribeClient(OkHttpClient(), "tok-123", preparer = preparer, testBase = server.url("/").toString().trimEnd('/'))
                    return runCatching { c.transcribe(m4a, TranscriptionOptions(5000), listener) }.exceptionOrNull() to listener
                }
                val good = ogg(3 * 960L + 312)
                // 960 samples at 16 kHz are 2880 at 48.
                for ((samples, file, why) in listOf(Triple(960L, ogg(0), "first position"), Triple(960L, ogg(48_000), "first position"), Triple(900L, good, "length"),
                    Triple(960L, good.copyOf(good.size - 1), "page"), Triple(960L, good + 0, "after the end"), Triple(960L, "x".toByteArray(), "page"))) {
                    val (e, listener) = run(samples, file)
                    assertEquals("${AudioPreparer.BROKEN} ($why)", (e as EngineException).message)
                    assertEquals(Billing.NOT_BILLED to false, e.billing to e.retryable)
                    assertFalse(listener.submitting)
                }
                // The encoder gave a packet less than the sound needs: one sample is missing, a little under one percent, or the end of 90 minutes.
                // An answer is ready, so that a file that does go out is a failure and not a wait.
                repeat(3) { server.enqueue(MockResponse().setBody("{\"text\":\"네\"}")) }
                for (samples in listOf(1177L, 48_000L, 16_000L * 60 * 90)) {
                    val needed = ((samples * 3 + 312 + 959) / 960).toInt()
                    val file = java.io.ByteArrayOutputStream().also { o ->
                        OggOpusWriter(o, 312, 16_000, 7).apply { repeat(needed - 1) { packet(byteArrayOf(0x48, 1, 1)) } }.finish(samples * 3)
                    }.toByteArray()
                    val (e, listener) = run(samples, file)
                    assertEquals("$samples", "${AudioPreparer.BROKEN} (length)", (e as? EngineException)?.message)
                    assertEquals(Billing.NOT_BILLED to false, (e as EngineException).let { it.billing to it.retryable })
                    assertFalse(listener.submitting)
                }
                assertEquals("requests", 0, server.requestCount)
                for (word in listOf("보내지 않았습니다", "청구되지 않았습니다", "다른 전사 엔진")) assertTrue(word, word in AudioPreparer.BROKEN)
                server.enqueue(MockResponse().setBody("{\"text\":\"네\"}"))
                assertNull(run(960, good).first)
                assertTrue(server.takeRequest().body.readByteString().indexOf(good) > 0)
                assertEquals("no copy stays", emptyList<File>(), dir.walk().filter { it.isFile }.toList())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun audioTheServerCannotRead() = runBlocking {
        val inner = """{"error":{"code":"invalid_audio","message":"Invalid or unsupported audio format: Error opening 72: Supported file format but file is malformed."}}"""
        val said = "MAI service returned an error: BadRequest - $inner"
        val bodies = listOf(inner, """{"error":{"code":400,"message":${JsonPrimitive(said)}}}""",
            """{"error":{"code":400,"message":"Provider returned error","metadata":{"raw":${JsonPrimitive(inner)}}}}""",
            """{"error":{"code":400,"message":"Provider returned error","metadata":{"provider_code":"invalid_audio"}}}""")
        MockWebServer().use { server ->
            for (azure in listOf(false, true)) for (b in bodies) {
                val e = server.failure(server.client(azure), 400, b)
                val told = e.messageKo.substringBefore(MaiErrors.SERVER)
                for (word in listOf("오디오 형식", "(400)", "요금은 없는 것으로 처리했습니다.", "다른 전사 엔진을 골라 주세요.")) assertTrue("$word in $told", word in told)
                assertEquals("the rule about money stays", Billing.NOT_BILLED to false, e.billing to e.retryable)
                assertTrue(e.messageKo, MaiErrors.SERVER in e.messageKo)
            }
            // Only for a 400: elsewhere the status says more.
            for (code in listOf(401, 413, 429, 500)) assertEquals(MaiErrors.message(code, inner, "tok-123"), server.failure(server.client(), code, inner).messageKo)
            for (code in listOf(401, 413, 422, 429, 500)) assertFalse("오디오 형식을" in MaiErrors.message(code, inner, "tok-123"))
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
            assertTrue(body.contains("name=\"audio\""))
            val definition = definition(body)
            assertEquals(setOf("enhancedMode", "diarization", "phraseList"), definition.keys)
            assertEquals("""{"enabled":true,"model":"MAI-Transcribe-2.5","modelOptions":{"timestamps":"word"}}""", definition["enhancedMode"].toString())
            assertEquals("""{"enabled":true}""", definition["diarization"].toString())
            assertEquals(1000, definition["phraseList"]!!.jsonObject["phrases"]!!.jsonArray.size)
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
            for (code in listOf(400,401,402,403,404,408,409,413,415,422,429,451,500,502,503,504)) {
                server.enqueue(MockResponse().setResponseCode(code))
                val e = runCatching { client.transcribe(sampleAudio, TranscriptionOptions(5000), Submission()) }.exceptionOrNull() as EngineException
                assertEquals(if (code >= 500 || code == 408) Billing.UNKNOWN else Billing.NOT_BILLED, e.billing)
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
            assertEquals(unanswered(502), failure.message)
            assertEquals(1, server.requestCount)
            val row = store.rows.single()
            assertTrue(row.interactionId!!.startsWith("mai:"))
            assertEquals(1667L, row.costMicros)
        }
    }

    private fun definition(body: String): JsonObject =
        Json.parseToJsonElement(Regex("""name="definition"[^{]*(\{.*\})\r\n--""").find(body)!!.groupValues[1]).jsonObject

    private val limit = ModelCatalog.BUILTIN_MAI.diarizeMaxMs!!

    @Test fun speakersAreAskedForAsTheOptionsAndTheModelSay() = runBlocking {
        val cases = listOf(
            TranscriptionOptions(limit, diarizeMaxMs = limit) to true,
            TranscriptionOptions(60_000, diarizeMaxMs = null) to true,
            TranscriptionOptions(60_000, diarizeMaxMs = 59_999) to false, // off by the options
            TranscriptionOptions(0, diarizeMaxMs = limit) to false,
        )
        for (azure in listOf(false, true)) MockWebServer().use { server ->
            for ((o, asked) in cases) assertEquals("$azure $o", asked, server.asksForSpeakers(azure, server.client(azure), o))
            // The options allow it, the model does not.
            val short = MaiTranscribeClient(OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER, "https://speech.cognitiveservices.azure.com",
                AudioPreparer(File(".")), server.url("/").toString().trimEnd('/'), ModelCatalog.BUILTIN_MAI.copy(diarizeMaxMs = 60_000))
            assertTrue(server.asksForSpeakers(azure, short, TranscriptionOptions(60_000, diarizeMaxMs = null)))
            assertFalse(server.asksForSpeakers(azure, short, TranscriptionOptions(60_001, diarizeMaxMs = null)))
        }
    }

    private suspend fun MockWebServer.asksForSpeakers(azure: Boolean, client: MaiTranscribeClient, o: TranscriptionOptions): Boolean {
        enqueue(MockResponse().setBody(if (azure) """{"combinedPhrases":[{"text":"하나"}]}""" else """{"text":"하나"}"""))
        client.transcribe(sampleAudio, o, Submission())
        val body = takeRequest().body.readUtf8()
        return if (azure) definition(body).also { assertFalse("locales" in it || "modelOptions" in it) }.containsKey("diarization")
        else Regex("""name="diarize"\r\n(?:.*\r\n)*?\r\ntrue\r\n""").containsMatchIn(body).also { assertEquals(it, "diarize" in body) }
    }

    private suspend fun MockWebServer.failure(client: MaiTranscribeClient, code: Int, body: String, o: TranscriptionOptions = TranscriptionOptions(5000)): EngineException {
        enqueue(MockResponse().setResponseCode(code).setBody(body))
        return runCatching { client.transcribe(sampleAudio, o, Submission()) }.exceptionOrNull() as EngineException
    }

    private fun refused(code: Int, said: String?) =
        "MAI가 요청을 거절했습니다 ($code). 요금은 없는 것으로 처리했습니다. 되풀이되면 다른 전사 엔진을 골라 주세요." + said?.let { "\n서버 응답: $it" }.orEmpty()

    @Test fun theServersReasonIsShownForEveryCode() = runBlocking {
        MockWebServer().use { server ->
            val c = server.client(true)
            fun body(m: String) = """{"error":{"code":"InvalidRequest","message":"$m"}}"""
            assertEquals(refused(400, "Unknown field enhancedMode.modelOptions.timestamps"), server.failure(c, 400, body("Unknown field enhancedMode.modelOptions.timestamps")).message)
            assertEquals(refused(404, "No model microsoft/mai-transcribe-2.5"), server.failure(c, 404, body("No model microsoft/mai-transcribe-2.5")).message)
            for (code in listOf(415, 422, 429)) {
                val e = server.failure(c, code, body("why"))
                assertEquals(if (code == 429) "MAI가 요청이 많아 거절했습니다 (429). 요금은 없는 것으로 처리했습니다. 잠시 뒤 다시 시도해 주세요.\n서버 응답: why" else refused(code, "why"), e.message)
                assertEquals(Billing.NOT_BILLED, e.billing)
                assertEquals(code == 429, e.retryable)
            }
            // The server may have run out of time after working on it: the text, the budget and the retry agree.
            val slow = server.failure(c, 408, body("why"))
            assertEquals(unanswered(408) + "\n서버 응답: why", slow.message)
            assertEquals(Billing.UNKNOWN to false, slow.billing to slow.retryable)
            assertEquals("MAI API 키와 권한을 확인해 주세요 (401).\n서버 응답: Access denied", server.failure(c, 401, body("Access denied")).message)
            val late = server.failure(c, 504, body("The operation was aborted due to timeout"))
            assertEquals(unanswered(504) + "\n서버 응답: The operation was aborted due to timeout", late.message)
            assertEquals(Billing.UNKNOWN to false, late.billing to late.retryable)
            // Only a code, the fields without "error" around them, a number for a code, and bodies that say nothing.
            assertEquals(refused(422, "InvalidLocale"), server.failure(c, 422, """{"error":{"code":"InvalidLocale"}}""").message)
            assertEquals(refused(400, "Invalid model"), server.failure(c, 400, """{"code":"InvalidRequest","message":"Invalid model"}""").message)
            assertEquals(refused(400, "400"), server.failure(c, 400, """{"error":{"code":400,"message":""}}""").message)
            for (nothing in listOf("", "<html>Bad Request</html>", "[]", """{"error":null}""", """{"error":{"message":{"a":1}}}"""))
                assertEquals(refused(400, null), server.failure(c, 400, nothing).message)
        }
    }

    /** Whatever the code: a text that speaks of money says what the budget does. */
    @Test fun theTextAndTheBudgetAgree() {
        for (code in 400..599) {
            val text = MaiErrors.message(code, null, "tok-123")
            if ("청구됐을 수" in text) assertEquals("$code", Billing.UNKNOWN, MaiErrors.billing(code))
            if ("요금은 없는" in text) assertEquals("$code", Billing.NOT_BILLED, MaiErrors.billing(code))
            if (MaiErrors.billing(code) == Billing.UNKNOWN) assertTrue("$code", "청구됐을 수" in text)
        }
    }

    @Test fun nothingSecretComesBackInAMessage() = runBlocking {
        val key = "sk-" + "or-v1-0123456789abcdef0123456789abcdef"
        val audio = "UklGRiQAAABXQVZFZm10IBAAAAABAAEA".repeat(20)
        fun client(server: MockWebServer) = MaiTranscribeClient(OkHttpClient(), key, preparer = AudioPreparer(File(".")), testBase = server.url("/").toString().trimEnd('/'))
        MockWebServer().use { server ->
            val c = client(server)
            for (m in listOf(
                "Incorrect key $key given", "Incorrect key ${key.take(14)}***${key.takeLast(4)} given", "Incorrect key ***${key.takeLast(8)} given",
                "Authorization: Bearer $key is wrong", "Ocp-Apim-Subscription-Key=$key", "header 'authorization': 'Bearer ${"other-secret"}'",
                "Cannot read https://acc.blob.core.windows.net/a.wav?sv=2024&sig=abc%2Bdef= now", "Cannot read acc.blob.core.windows.net/a?x=1&sig=abc%2Bdef", "signature=\"acc.blob.core.windows.net/a?sig=abc%2Bdef other-secret\"",
                "Bad file $audio", "x".repeat(MaiErrors.MAX - 12) + " " + key, "${"단어 ".repeat(60)}$key",
            )) for (code in listOf(400, 500)) {
                val shown = server.failure(c, code, buildJsonObject { putJsonObject("error") { put("message", m) } }.toString()).message!!
                for (secret in listOf("sk-or", "0123456", "89abcdef", "cdef", "other-secret", "blob.core", "sig=", "abc%2B", "UklGR")) assertFalse("$secret in $shown", secret in shown)
                assertTrue(shown, shown.length < MaiErrors.MAX + 80)
            }
        }
    }

    /** Made-up values in every shape an authorization may come back in. None of [SECRETS] may be shown (or stored, or backed up: it is the same text). */
    @Test fun noPartOfAnAuthorizationWithSeveralFieldsComesBack() = runBlocking {
        val secrets = listOf("Garam", "f00dcafe", "AKIA0", "20261224", "host;x-date", "beefbeef", "c2VjcmV0", "n0nce", "0pAque", "s3ss10n", "tail99")
        val digest = """Digest username="Garam", realm="stt", nonce="n0nce1", uri="/v1", response="f00dcafe12", opaque="0pAque""""
        val aws = "AWS4-HMAC-SHA256 Credential=AKIA0/20261224/east/stt, SignedHeaders=host;x-date, Signature=beefbeef01"
        val said = buildList {
            for (v in listOf(digest, aws, "Basic c2VjcmV0", "Bearer " + "c2VjcmV0", "HMAC Credential=AKIA0&Signature=beefbeef01", "SharedKey acc:c2VjcmV0", "MAC id=\"AKIA0\", mac=\"beefbeef\"", "Negotiate c2VjcmV0")) {
                add("Bad header Authorization: $v"); add("bad header AUTHORIZATION=$v, x=tail99"); add("bad header proxy-authorization : $v")
                add("Bad request {\"headers\":{\"Authorization\":\"$v\",\"Cookie\":\"sid=s3ss10n\"}}")
                add("Bad request {\\\"authorization\\\": \\\"${v.replace("\"", "\\\"")}\\\"}")
                add("Bad header\nAuthorization: ${v.replace(", ", ",\n\t")}\nHost: tail99"); add("Bad header Authorization:\r\n $v")
                add("Bad value $v"); add("bad value ${v.uppercase()}"); add("bad value ${v.lowercase()}")
            }
            add("Bad: Credential=AKIA0/20261224, Signature = beefbeef01"); add("Bad: \"signature\": \"beefbeef01\", \"nonce\":\"n0nce1\""); add("Bad Set-Cookie: sid=s3ss10n; Path=/"); add("Bad X-Amz-Security-Token: s3ss10n")
            // The cut comes last: the start of a value right at the limit is not left behind.
            for (n in MaiErrors.MAX - 40..MaiErrors.MAX) add("가".repeat(n) + " Authorization: $digest")
        }
        MockWebServer().use { server ->
            val c = server.client()
            for (m in said) for (code in listOf(400, 401, 500)) {
                val shown = server.failure(c, code, buildJsonObject { putJsonObject("error") { put("message", m) } }.toString()).message!!
                for (x in secrets) assertFalse("$x in $shown", x.lowercase() in shown.lowercase())
            }
        }
        // What was wrong is still told.
        for (plain in listOf("Unknown field keyterms[]", "Missing Authorization header", "The basic plan has no diarization", "Invalid signature", "Invalid value for timestamp_granularities: segment"))
            assertEquals(plain, MaiErrors.clean(plain, "tok-123"))
        assertEquals("Bad header (가림)", MaiErrors.clean("Bad header Authorization: $digest", "tok-123"))
    }

    /** OpenRouter's error with [metadata] as documented; [message] is what its API reference shows for a provider's error. */
    private fun passedOn(metadata: String, message: String? = "Provider returned error") =
        """{"error":{"code":400,${message?.let { "\"message\":${JsonPrimitive(it)}," }.orEmpty()}"metadata":$metadata}}"""

    private fun raw(text: String) = """{"raw":${JsonPrimitive(text)},"provider_name":"Azure"}"""

    @Test fun theProvidersOwnReasonIsShown() = runBlocking {
        val inner = """{"error":{"code":"InvalidAudio","message":"Too many channels"}}"""
        val cases = listOf(
            // The provider's answer as text, as an object, and as plain words.
            passedOn(raw(inner)) to "Too many channels",
            passedOn("""{"raw":$inner}""") to "Too many channels",
            passedOn(raw("Too many channels")) to "Too many channels",
            passedOn(raw("[InvalidAudio] Too many channels")) to "[InvalidAudio] Too many channels",
            // error.message, message, error.code, code.
            passedOn("""{"raw":{"code":"d","message":"b","error":{"code":"c","message":"a"}}}""") to "a",
            passedOn("""{"raw":{"code":"d","message":"b","error":{"code":"c"}}}""") to "b",
            passedOn("""{"raw":{"code":"d","error":{"code":"c","message":" "}}}""") to "c",
            passedOn("""{"raw":{"code":"d","error":null}}""") to "d",
            // The outer message is kept when it says something, and the same words are said once.
            passedOn(raw(inner), "Invalid request") to "Too many channels / Invalid request",
            passedOn(raw(inner), "too many channels.") to "Too many channels",
            passedOn(raw(inner), "Azure: Too many channels (stereo)") to "Azure: Too many channels (stereo)",
            passedOn(raw("Provider returned error")) to "Provider returned error",
            passedOn(raw(inner), null) to "Too many channels",
            // Only the provider's code. The second is the example in the documentation.
            passedOn("""{"provider_code":"InvalidAudio"}""") to "Provider returned error / InvalidAudio",
            passedOn("""{"error_type":"rate_limit_exceeded","provider_code":"rate_limited"}""", "Rate limit exceeded") to "Rate limit exceeded / rate_limited",
            passedOn("""{"provider_code":"InvalidAudio"}""", "InvalidAudio: stereo") to "InvalidAudio: stereo",
            passedOn("""{"provider_code":"InvalidAudio"}""", null) to "InvalidAudio",
            passedOn("""{"raw":"","provider_code":"InvalidAudio"}""") to "Provider returned error / InvalidAudio",
            passedOn("""{"raw":$inner,"provider_code":"InvalidAudio"}""") to "Too many channels",
        )
        MockWebServer().use { server ->
            val c = server.client()
            for ((body, said) in cases) assertEquals(body, refused(400, said), server.failure(c, 400, body).message)
        }
    }

    @Test fun whatCannotBeReadInTheProvidersAnswerIsNotShown() = runBlocking {
        val audio = "UklGRiQAAABXQVZFZm10IBAAAAABAAEA"
        val unreadable = listOf(
            "null", "[]", "5", "true", "{}", "\"\"", "\"  \"", """["$audio"]""", """{"error":"$audio"}""", """{"message":{"audio":"$audio"}}""", """{"audio":"$audio","detail":"$audio"}""",
        ) + listOf(
            "<html><body>502 $audio</body></html>", "<!DOCTYPE html>\n<p>x", "upstream said <HTML>$audio", "{\"error\":{\"message\":\"Bad $audio", "[{\"message\":\"$audio\"}]", "{$audio",
            "RIFF\u0000\u0001WAVEfmt data", "RIFF\uFFFD\uFFFD data", audio, audio.repeat(1500), "[".repeat(30_000), "{\"a\":".repeat(9_000), "a/".repeat(30_000),
        ).map { JsonPrimitive(it).toString() }
        MockWebServer().use { server ->
            val c = server.client()
            val start = System.nanoTime()
            for (r in unreadable) {
                assertEquals(r.take(80), refused(400, "Provider returned error"), server.failure(c, 400, passedOn("""{"raw":$r}""")).message)
                // The code is still there to tell.
                assertEquals(r.take(80), refused(400, "Provider returned error / InvalidAudio"), server.failure(c, 400, passedOn("""{"raw":$r,"provider_code":"InvalidAudio"}""")).message)
            }
            for (m in listOf("null", "[]", "\"x\"", "{}", """{"provider_code":null}""", """{"provider_code":{"a":1}}""")) assertEquals(m, refused(400, "Provider returned error"), server.failure(c, 400, passedOn(m)).message)
            // The whole answer is broken, or longer than what is read of it.
            for (body in listOf(passedOn(raw("Too short")).dropLast(3), passedOn(raw("why ".repeat(20_000))))) assertEquals(refused(400, null), server.failure(c, 400, body).message)
            assertTrue("a long answer holds nothing up", System.nanoTime() - start < 20_000_000_000)
        }
    }

    @Test fun nothingSecretComesBackFromTheProvidersAnswer() {
        val key = "sk-" + "or-v1-0123456789abcdef0123456789abcdef"
        val digest = """Digest username="Garam", realm="stt", nonce="n0nce1", response="f00dcafe12", opaque="0pAque""""
        val aws = "AWS4-HMAC-SHA256 Credential=AKIA0/20261224/east/stt, SignedHeaders=host;x-date, Signature=beefbeef01"
        val audio = "UklGRiQAAABXQVZFZm10IBAAAAABAAEA".repeat(20)
        val secrets = listOf("sk-or", "0123456", "89abcdef", "Garam", "f00dcafe", "n0nce", "0pAque", "AKIA0", "20261224", "beefbeef", "blob.core", "sig=", "abc%2B", "UklGR")
        val said = listOf(
            "Incorrect key $key given", "Incorrect key ${key.take(14)}***${key.takeLast(4)} given", "Bad header Authorization: $digest", "Bad header Authorization: $aws", "Bad value $digest", "Bad value $aws",
            "Cannot read https://acc.blob.core.windows.net/a.wav?sv=2024&sig=abc%2Bdef= now", "Cannot read acc.blob.core.windows.net/a?x=1&sig=abc%2Bdef", "Bad file $audio",
        ) + (MaiErrors.MAX / 2 - 40..MaiErrors.MAX / 2 + 5).map { "가".repeat(it) + " $key" } + (MaiErrors.MAX - 40..MaiErrors.MAX).map { "가".repeat(it) + " Authorization: $digest" } +
            // Where the reading of a long answer ends.
            (3950..4000 step 3).map { "Authorization: x ".padEnd(it, '가') + " $key tail" } + (3950..4000 step 3).map { "가 ".repeat(2000).take(it) + key }
        // Without a server: the text is the one the client throws, and there are thousands of bodies.
        fun shown(body: String) = MaiErrors.message(400, body, key)
        fun check(body: String, what: String) {
            val shown = shown(body)
            for (x in secrets) assertFalse("$x in $shown ($what)", x.lowercase() in shown.lowercase())
            assertTrue(shown, shown.substringAfter(MaiErrors.SERVER).length <= MaiErrors.MAX)
        }
        for (m in said) {
            val v = JsonPrimitive(m).toString()
            val answer = """{"error":{"code":"x","message":$v}}"""
            for (outer in listOf("Provider returned error", "Invalid request", "why ".repeat(100), m)) {
                check(passedOn(raw(m), outer), "text"); check(passedOn(raw(answer), outer), "JSON in text"); check(passedOn("""{"raw":$answer}""", outer), "object")
                check(passedOn("""{"provider_code":$v}""", outer), "code"); check(passedOn(raw(answer.dropLast(2)), outer), "broken")
            }
            // Fields that are not a reason are not looked at.
            assertEquals(refused(400, "Too short"), shown(passedOn("""{"raw":{"message":"Too short","request":{"headers":{"Authorization":$v}},"details":$v}}""")))
        }
        // What is hidden in one of the two takes nothing from the other.
        assertEquals(refused(400, "Bad header (가림) / Invalid request"), shown(passedOn(raw("Bad header Authorization: $digest"), "Invalid request")))
        assertEquals(refused(400, "Too short / Bad header (가림)"), shown(passedOn(raw("Too short"), "Bad header Authorization: $digest")))
    }

    /** The ways a short value may stand next to the name of its field, with either separator. */
    private fun named(value: String): List<String> = buildList {
        for (name in listOf("sig", "token", "SIG", "Token", "signature", "access_token", "accessToken", "id_token", "session-token", "auth-token", "subscription-key", "x_sig", "apiKey", "api_key", "key", "secret", "client_secret", "password", "nonce", "mac", "response"))
            for (sep in listOf("=", ":")) {
                for (gap in listOf(sep, " $sep", "$sep ", " $sep  ", "$sep\n")) add("Bad request $name$gap$value now")
                add("Bad request $name$sep\"$value\" now"); add("Bad request $name$sep '$value' now"); add("Bad request '$name' $sep \"x $value\" now")
                add("Bad request {\"$name\"$sep\"$value\"} now"); add("Bad request {\"a\":1, \"$name\" $sep \"$value\"} now"); add("Bad request {\\\"$name\\\"$sep \\\"$value\\\"} now")
                add("Bad request {\"$name\"$sep[\"$value\"]} now"); add("Bad request $name$sep Basic $value now"); add("Bad request ($name)$sep $value now")
            }
    }

    @Test fun aNamedValueIsHiddenHoweverShort() {
        for (value in listOf("q", "q7", "q7Z", "q7Zv", "q7Zvx", "9", "q7Zvx-9q7Zvx-9q7Zvx-9q7Zvx-9q7Zvx")) for (m in named(value)) {
            val shown = MaiErrors.clean(m, "tok-123")
            assertTrue("$m -> $shown", shown.startsWith("Bad request ") && "(가림)" in shown && (shown.endsWith(" now") || "api" in m)) // "api-key: …" is a header: all after it goes
            assertFalse("$m -> $shown", Regex("(?<![A-Za-z])" + Regex.escape(value) + "(?![A-Za-z])").containsMatchIn(shown))
        }
        for (plain in listOf("Too many channels", "locale 'xx' is not supported", "Unsupported response_format: verbose_json", "Invalid value for timestamp_granularities: segment", "max_tokens: 5 is too small",
            "Unknown field keyterms[]: must be a list", "Invalid token", "The key is missing", "Audio too long: 2778 s, limit: 1200 s", "monkey: not a language"))
            assertEquals(plain, MaiErrors.clean(plain, "tok-123"))
    }

    /** Not the text alone: what the worker stores of it, what is read back for the screen, and every object of a backup. */
    @Test fun noShortValueIsStoredShownOrBackedUp() = runBlocking {
        // Letters that nothing else here has, so that finding one means it came through.
        val marks = listOf("Ж", "ЖЩ", "ЖЩЮ", "ЖЩЮЭ", "ЖЩЮЭЫ")
        val bodies = marks.flatMap(::named).flatMap { m ->
            val v = JsonPrimitive(m)
            listOf(passedOn(raw(m)), passedOn("""{"raw":{"error":{"message":$v}}}"""), passedOn(raw("""{"error":{"code":"x","message":$v}}""")), passedOn("""{"raw":{"code":$v}}"""),
                passedOn("""{"provider_code":$v}"""), passedOn("{}", m), passedOn(raw("Too short"), m))
        }
        MockWebServer().use { server ->
            val c = server.client()
            // The server's way for a few, the function that it ends in for all.
            for (body in bodies.filterIndexed { i, _ -> i % 199 == 0 }) assertEquals(MaiErrors.message(400, body, "tok-123"), server.failure(c, 400, body).messageKo)
        }
        val reasons = bodies.map { MaiErrors.message(400, it, "tok-123") }.distinct()
        val dir = kotlin.io.path.createTempDirectory("kirok-reason").toFile()
        try {
            val file = File(dir, "app.db")
            val db = BackupTestDb(file)
            reasons.forEachIndexed { i, reason -> BackupSamples.recording(db, i + 1L, state = "NEEDS_ACTION", reason = reason) }
            val stored = db.query("SELECT stateReason FROM recordings ORDER BY id").map { it["stateReason"] as String }
            assertEquals(reasons, stored)
            val stage = io.github.stopthinkingman.kirok.data.backup.ObjectStaging(File(dir, "stage").apply { mkdirs() })
            val exporter = io.github.stopthinkingman.kirok.data.backup.BackupExporter(db, stage, { null }, emptyList(), includePhotos = false, includeVoice = true)
            val (units, globals) = io.github.stopthinkingman.kirok.data.backup.BackupSnapshots.exportAll(exporter, emptyMap())
            val objects = (units.map { it.ref.objectSha } + globals.all()).map { io.github.stopthinkingman.kirok.data.backup.BackupFormat.gunzip(stage.file(it).inputStream()) }
            assertEquals(reasons.size, units.size)
            assertTrue("the reason is in the backup", objects.any { "Bad request" in it })
            db.close()
            // The notification has the stored text itself; the screen has it in two parts.
            val shown = stored.flatMap { s -> io.github.stopthinkingman.kirok.ui.common.ReasonText.of(s).let { listOfNotNull(it.guide, it.server) } }
            val bytes = String(file.readBytes(), Charsets.UTF_8)
            for (letter in "ЖЩЮЭЫ") {
                for (t in reasons + shown + objects) assertFalse("$letter in ${t.take(400)}", letter in t)
                assertFalse("$letter in the database file", letter in bytes)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun aLongReasonOfTheProviderLeavesRoomForTheOther() {
        fun reason(raw: String, message: String) = MaiErrors.reason(passedOn(raw(raw), message), "tok-123")!!
        val long = "가나다 ".repeat(300)
        val other = "why ".repeat(300)
        assertEquals(MaiErrors.MAX, reason(long, "Provider returned error").length)
        reason(long, "Invalid request").let { assertEquals(MaiErrors.MAX, it.length); assertTrue(it, it.startsWith("가나다") && it.endsWith("… / Invalid request")) }
        reason("Too short", other).let { assertEquals(MaiErrors.MAX, it.length); assertTrue(it, it.startsWith("Too short / why") && it.endsWith("…")) }
        reason(long, other).let { assertTrue(it, it.length in MaiErrors.MAX - 1..MaiErrors.MAX && it.startsWith("가나다") && "… / why" in it && it.endsWith("…")) }
    }

    /** Only the HTTP status counts, whatever the provider's own code says. */
    @Test fun theProvidersCodeChangesNothingAboutMoneyAndRetries() = runBlocking {
        MockWebServer().use { server ->
            val c = server.client()
            for (code in listOf(400, 403, 408, 422, 429, 500, 502, 504, 524, 529)) for (inner in listOf(400, 408, 429, 500)) {
                val e = server.failure(c, code, passedOn("""{"provider_code":"$inner","raw":{"error":{"code":$inner,"message":"why"}}}"""))
                assertEquals("$code $inner", MaiErrors.billing(code) to (code == 429), e.billing to e.retryable)
                assertTrue(e.message, e.message!!.endsWith("\n서버 응답: why"))
            }
        }
    }

    @Test fun theReasonIsShortenedAndWhatToDoIsNot() = runBlocking {
        val long = """{"error":{"message":"${"가나다 ".repeat(200)}"}}"""
        assertEquals(MaiErrors.MAX, MaiErrors.reason(long, "tok-123")!!.length)
        for (azure in listOf(false, true)) MockWebServer().use { server ->
            val c = server.client(azure)
            for (code in listOf(400, 404, 408, 422, 429, 500, 502, 503, 504, 520, 524)) {
                val e = server.failure(c, code, long, TranscriptionOptions(16 * 60_000L))
                assertEquals("$code", code, e.code)
                assertEquals("$code", code == 408 || code >= 500, e.message!!.substringBefore(MaiErrors.SERVER) == unanswered(code))
                assertEquals("$code", MaiErrors.MAX, e.message!!.substringAfter(MaiErrors.SERVER).length)
                assertFalse("$code", ".." in e.message!!)
                assertFalse("the speakers have nothing to do with it", "화자" in e.message!!)
            }
        }
    }

    private fun unanswered(code: Int) = "MAI 서버가 처리 중에 응답하지 못했습니다 ($code). 요금이 청구됐을 수 있습니다. 다른 전사 엔진을 고를 수도 있습니다."

    /** What the next try does stands before the other engines, and before what the server said. */
    @Test fun whatTheNextTryDoes() {
        val next = "다시 시도하면 녹음을 나눠 보냅니다."
        assertEquals("MAI 서버가 처리 중에 응답하지 못했습니다 (520). 요금이 청구됐을 수 있습니다. $next 다른 전사 엔진을 고를 수도 있습니다.\n서버 응답: why",
            MaiErrors.withNext(MaiErrors.message(520, """{"error":{"message":"why"}}""", "k"), next))
        assertEquals("MAI의 응답을 받지 못했습니다. 요금이 청구됐을 수 있습니다. $next 다른 전사 엔진을 고를 수도 있습니다.", MaiErrors.withNext(MaiErrors.LOST, next))
        assertEquals("${MaiErrors.BAD_RESPONSE} 요금이 청구됐을 수 있습니다. $next", MaiErrors.withNext(MaiErrors.badResponse("{}", "k"), next))
        assertEquals("nothing is promised where nothing is said about a next try", MaiErrors.message(401, null, "k"), MaiErrors.withNext(MaiErrors.message(401, null, "k"), next))
    }

    @Test fun anUnreadableAnswerIsNotALostOneAndIsNeverSentAgain() = runBlocking {
        for (azure in listOf(false, true)) for (body in listOf("", "{}", "<html>", """{"text":"","words":[]}""", """{"combinedPhrases":[{"text":""}],"phrases":[]}""",
            """{"text":"x","words":[{"word":"x","start":"soon"}]}""".takeIf { !azure } ?: """{"phrases":[{"text":"x","offsetMilliseconds":"soon"}]}""")) MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(body))
            val store = BudgetLedgerTest.FakeStore()
            val ledger = io.github.stopthinkingman.kirok.data.budget.BudgetLedger(store)
            ledger.reserve(1, 60000, 10000, 1, 1667)
            val listener = object : TranscribeListener {
                override suspend fun onInteractionCreated(interactionId: String) { ledger.confirm(1, interactionId, 60000, 1667, 1) }
            }
            val e = runCatching { server.client(azure).transcribe(sampleAudio, TranscriptionOptions(60000), listener) }.exceptionOrNull() as EngineException
            assertEquals("MAI가 보낸 전사 결과가 비었거나 읽을 수 없습니다. 요금이 청구됐을 수 있으니 확인 후 다시 시도해 주세요.", e.message)
            assertEquals(Billing.UNKNOWN to false, e.billing to e.retryable)
            assertEquals(1, server.requestCount)
            assertEquals(1667L, store.rows.single().costMicros)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"${"가".repeat(5000)}"}""").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val e = runCatching { server.client().transcribe(sampleAudio, TranscriptionOptions(5000), Submission()) }.exceptionOrNull() as EngineException
            assertEquals(Triple(MaiErrors.LOST, Billing.UNKNOWN, null), Triple(e.message, e.billing, e.code))
        }
    }

    @Test fun aServerErrorIsSentOnceEvenWhenItAsksForMore() = runBlocking {
        for (azure in listOf(false, true)) for (code in listOf(408, 500, 502, 503, 504)) MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "0")) }
            val e = runCatching { server.client(azure).transcribe(sampleAudio, TranscriptionOptions(5000), Submission()) }.exceptionOrNull() as EngineException
            assertFalse("$code", e.retryable)
            assertEquals("$code", 1, server.requestCount)
        }
    }

    @Test fun timesMayBeDecimal() {
        fun azure(at: String, long: String) = parseStt(Json.parseToJsonElement(
            """{"combinedPhrases":[{"text":"하나"}],"phrases":[{"speaker":1,"words":[{"text":"하나","offsetMilliseconds":$at,"durationMilliseconds":$long}]}]}""").jsonObject, SttEngineId.MAI_2_5, true).words.single()
        assertEquals(1235L to 1335L, azure("1234.5", "100.25").let { it.startMs to it.endMs })
        assertEquals(1234L to 1334L, azure("1234", "\"100\"").let { it.startMs to it.endMs })
        assertEquals(2_000L, azure("2.0E3", "0").startMs)
        val word = parseStt(Json.parseToJsonElement("""{"text":"x","words":[{"word":"x","start_ms":10.6,"end_ms":20.4}]}""").jsonObject, SttEngineId.MAI_2_5).words.single()
        assertEquals(11L to 20L, word.startMs to word.endMs)
    }

    @Test fun onlyMicrosoftsHostsGetTheKey() {
        val at = "@"
        for (good in listOf("https://a.cognitiveservices.azure.com", "https://my-res1.services.ai.azure.com", "https://my-res1.services.ai.azure.com/")) assertTrue(good, validAzureEndpoint(good))
        for (bad in listOf("http://a.services.ai.azure.com", "https://evil-services.ai.azure.com.example.com", "https://evil-services.ai.azure.com", "https://a.services.ai.azure.com.example.com",
            "https://user${at}a.services.ai.azure.com", "https://a.services.ai.azure.com${at}example.com", "https://user:pw${at}a.cognitiveservices.azure.com", "https://services.ai.azure.com", "https://a.b.services.ai.azure.com",
            "https://example.com/a.services.ai.azure.com", "https://example.com#.services.ai.azure.com", "https://a.services.ai.azure.com:8443", "https://a.services.ai.azure.com/api/projects/p",
            "https://a.servicesxai.azure.com", "https://a.services.ai.azure.com\nx", " https://a.services.ai.azure.com", "a.services.ai.azure.com", "")) assertFalse(bad, validAzureEndpoint(bad))
    }

}

internal fun assertPrivateUpload(request: RecordedRequest, body: String) {
    assertFalse("010-0000-0000" in request.headers.toString() + body)
    assertFalse(sampleAudio.displayName in request.headers.toString() + body)
    assertTrue("filename=\"audio.wav\"" in body)
}
