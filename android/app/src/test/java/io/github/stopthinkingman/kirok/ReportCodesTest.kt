package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.stt.Billing
import io.github.stopthinkingman.kirok.network.stt.BridgeLocalSttClient
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportModel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/** What the clients make of an answer, and that the users of the app notice nothing of it. */
class ReportCodesTest {
    private val server = MockWebServer()
    /** Without the second try that OkHttp makes of its own after a 408: the server here has one answer. */
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    @Test fun anEngineExceptionIsWhatItWas() {
        val plain = EngineException("문구")
        assertEquals("문구", plain.message); assertEquals("문구", plain.messageKo); assertNull(plain.cause); assertNull(plain.code)
        assertEquals(false, plain.retryable); assertEquals(Billing.NOT_BILLED, plain.billing); assertEquals(ReportCode.OTHER, plain.reportCode)
        // AudioPreparer adds the cause afterwards; only once, as with every exception.
        val io = IOException("x")
        assertSame(io, EngineException("문구").apply { initCause(io) }.cause)
        val with = EngineException("문구", true, Billing.UNKNOWN, 503, io, ReportCode.HTTP_5XX)
        assertSame(io, with.cause); assertEquals("문구", with.message)
    }

    private fun gemini(code: Int, body: String): GeminiException = runBlocking {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
        val client = GeminiTranscribeClient(http = http, apiKey = { "k" }, baseUrl = server.url("/").toString())
        runCatching { client.getFile("files/x") }.exceptionOrNull() as GeminiException
    }

    /** Both forms of error: that of the Interactions API and Google's common one. */
    @Test fun aGeminiKeyOrProjectIsNoBadRequest() {
        fun code(body: String, n: Int = 400) = ReportCodes.transcribe(gemini(n, body)).code
        assertEquals(ReportCode.PRECONDITION, code("""{"error":{"code":"failed_precondition","message":"m"}}"""))
        assertEquals(ReportCode.PRECONDITION, code("""{"error":{"code":400,"status":"FAILED_PRECONDITION","message":"m"}}"""))
        assertEquals(ReportCode.AUTH, code("""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"m","details":[{"x":1},{"@type":"t","reason":"API_KEY_INVALID"}]}}"""))
        assertEquals(ReportCode.AUTH, code("""{"error":{"code":"authentication"}}"""))
        // The answer of the Interactions API to an invented key on 2026-12-24: its fields, status and reason; the other texts are made up.
        assertEquals(ReportCode.AUTH, code("""[{"error":{"code":400,"message":"m","status":"INVALID_ARGUMENT","details":[
            {"@type":"t","reason":"API_KEY_INVALID","domain":"d","metadata":{"service":"s"}},{"@type":"t","locale":"l","message":"m"}]}}]"""))
        assertEquals(ReportCode.PRECONDITION, code("""[{"error":{"code":400,"status":"FAILED_PRECONDITION"}}]"""))
        assertEquals(ReportCode.BAD_REQUEST, code("""{"error":{"code":"invalid_request","message":"API_KEY_INVALID FAILED_PRECONDITION"}}"""))
        for (junk in listOf("", "<html>", "[]", "[1]", "[[]]", """{"error":"x"}""", """{"error":{"details":{"reason":"API_KEY_INVALID"}}}""")) assertEquals(junk, ReportCode.BAD_REQUEST, code(junk))
        assertEquals(ReportCode.HTTP_5XX, code("", 503)); assertEquals(ReportCode.TIMEOUT, code("", 408)); assertEquals(ReportCode.RATE_LIMITED, code("", 429))
        assertEquals(ReportCode.AUTH, code("", 403)); assertEquals(ReportCode.HTTP_4XX, code("", 409))
        // The message shown is still the first 500 characters of the answer.
        assertEquals("y".repeat(500), gemini(400, "y".repeat(900)).message)
        assertEquals(ReportCode.EMPTY_AUDIO, ReportCodes.transcribe(GeminiException.FileProcessingFailed("m", ReportCode.EMPTY_AUDIO)).code)
    }

    private fun pc(answer: MockResponse): Throwable = runBlocking {
        server.enqueue(answer)
        runCatching { BridgeLocalSttClient(http, server.url("/").toString(), "t").resume("br:x", null, object : TranscribeListener {}) }.exceptionOrNull()!!
    }

    @Test fun aPcThatIsOffIsNoFailedTranscription() {
        fun check(code: ReportCode, http: Int?, message: String, retry: Boolean, r: MockResponse) {
            val e = pc(r) as EngineException
            assertEquals(code, e.reportCode); assertEquals(http, e.code); assertEquals(message, e.messageKo); assertEquals(retry, e.retryable)
        }
        val off = "PC 브리지 전사 오류 "
        check(ReportCode.OFFLINE, 502, "$off(502)", true, MockResponse().setResponseCode(502).setBody("bad gateway"))
        check(ReportCode.TRANSCRIBE_FAILED, 502, "$off(502)", true, MockResponse().setResponseCode(502).setBody("""{"error_code":"transcribe_failed"}"""))
        check(ReportCode.TRANSCRIBE_TIMEOUT, 504, "$off(504)", true, MockResponse().setResponseCode(504).setBody("""{"error_code":"transcribe_timeout"}"""))
        check(ReportCode.BAD_REQUEST, 400, "$off(400)", false, MockResponse().setResponseCode(400).setBody("""{"error_code":"bad_request"}"""))
        check(ReportCode.TRANSCRIBE_BUSY, 429, "$off(429)", true, MockResponse().setResponseCode(429).setBody("""{"error_code":"transcribe_busy"}"""))
        check(ReportCode.OTHER, 500, "$off(500)", true, MockResponse().setResponseCode(500).setBody("""{"error_code":"something new"}"""))
        check(ReportCode.HTTP_5XX, 500, "$off(500)", true, MockResponse().setResponseCode(500))
        check(ReportCode.JOB_FAILED, 200, "PC 로컬 전사에 실패했습니다. 브리지 설정을 확인해 주세요.", false, MockResponse().setBody("""{"status":"failed"}"""))
        val cut = pc(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) as EngineException
        assertEquals(ReportCode.OFFLINE, cut.reportCode); assertTrue(cut.retryable && cut.cause is IOException)
        assertEquals(ReportCode.JOB_MISSING, ReportCodes.transcribe(pc(MockResponse().setResponseCode(404))).code)
        assertEquals(ReportCode.BAD_RESPONSE, ReportCodes.transcribe(pc(MockResponse().setBody("{broken"))).code)
    }

    @Test fun theBridge() {
        fun code(e: Throwable) = ReportCodes.bridge(e).code
        assertEquals(ReportCode.INVALID_OUTPUT, code(BridgeException.Api(200, "invalid_output", "x")))
        assertEquals(ReportCode.HTTP_5XX, code(BridgeException.Api(500, "http_500", null)))
        assertEquals(ReportCode.OTHER, code(BridgeException.Api(500, "http_404", null)))
        assertEquals(ReportCode.OTHER, code(BridgeException.Api(500, "say anything", null)))
        assertEquals("a code of the backup is none of a summary", ReportCode.OTHER, code(BridgeException.Api(422, "hash_mismatch", null)))
        assertEquals(ReportCode.HASH_MISMATCH, ReportCodes.backupPc(BridgeException.Api(422, "hash_mismatch", null)).code)
        assertEquals(ReportCode.HASH_MISMATCH, ReportCodes.backupPc(BridgeException.Protocol("m", ReportCode.HASH_MISMATCH)).code)
        assertEquals(ReportCode.MISSING_OBJECTS, ReportCodes.backupPc(BackupException.Corrupt("missing_objects")).code)
        assertEquals(ReportCode.CORRUPT, ReportCodes.backupPc(BackupException.Corrupt("anything")).code)
        assertEquals(ReportCode.OTHER, code(IllegalStateException()))
    }

    /** An answer that broke off looks like broken JSON; its cause tells the two apart. */
    @Test fun aBrokenOffAnswerKeepsItsCause() = runBlocking {
        val client = BridgeClient(http, server.url("/").toString(), "t")
        server.enqueue(MockResponse().setBody("x".repeat(4000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertTrue((runCatching { client.health() }.exceptionOrNull() as BridgeException.Protocol).cause is IOException)
        server.enqueue(MockResponse().setBody("not json"))
        assertNull((runCatching { client.health() }.exceptionOrNull() as BridgeException.Protocol).cause)
    }

    @Test fun drive() {
        fun code(e: Throwable) = ReportCodes.backupDrive(e).code
        assertEquals(ReportCode.AUTH_CONFIG, code(DriveException.Unavailable("auth_10")))
        for (r in listOf("auth_16", "auth_8", "auth_error", "x")) assertEquals(r, ReportCode.AUTH_OTHER, code(DriveException.Unavailable(r)))
        assertEquals(ReportCode.OFFLINE, code(DriveException.Unavailable("auth_7"))); assertEquals(ReportCode.NO_GMS, code(DriveException.Unavailable("no_gms")))
        assertEquals(ReportCode.NOT_FOUND, code(DriveException.Api(404, "notFound"))); assertEquals(ReportCode.BAD_REQUEST, code(DriveException.Api(400, "x")))
        assertEquals(ReportCode.FILE_ID, code(BackupException.Corrupt("file_id")))
    }

    @Test fun mai() {
        assertEquals(ReportCode.INVALID_AUDIO, ReportCodes.mai(400, azure = true, badAudio = true))
        assertEquals(ReportCode.BAD_ENDPOINT, ReportCodes.mai(404, azure = true, badAudio = false))
        assertEquals(ReportCode.NOT_FOUND, ReportCodes.mai(404, azure = false, badAudio = false))
        assertEquals(ReportCode.BAD_REQUEST, ReportCodes.mai(400, azure = false, badAudio = false))
        assertEquals(ReportCode.TIMEOUT, ReportCodes.mai(408, azure = false, badAudio = false))
        assertEquals(ReportCode.HTTP_5XX, ReportCodes.mai(503, azure = true, badAudio = false))
        assertEquals(ReportCode.BODY_TOO_LARGE, ReportCodes.mai(413, azure = false, badAudio = false))
    }

    @Test fun outOfMemoryIsSeenThroughItsWrapping() {
        assertEquals(ReportCode.OUT_OF_MEMORY, ReportCodes.transcribe(IllegalStateException(OutOfMemoryError())).code)
        assertEquals(ReportCode.OTHER, ReportCodes.transcribe(IllegalStateException()).code)
    }

    /** The models in the lists the app is built with, no more and no less. */
    @Test fun builtInModels() {
        val c = io.github.stopthinkingman.kirok.network.stt.ModelCatalog.BUILTIN
        val stt = kotlinx.serialization.json.Json.parseToJsonElement(File("src/main/assets/stt-catalog.json").readText()) as kotlinx.serialization.json.JsonObject
        val phone = (stt.getValue("models") as kotlinx.serialization.json.JsonArray).map { ((it as kotlinx.serialization.json.JsonObject).getValue("id") as kotlinx.serialization.json.JsonPrimitive).content }
        val all = c.gemini.models.map { it.id } + c.mai.models.map { it.id } + phone
        assertEquals(all.toSet() + "custom", ReportModel.entries.map { it.wire }.toSet())
        for (id in all) assertEquals(id, ReportCodes.model(id).wire)
        for (id in listOf("", "Gemini-Transcribe-1", "my-model")) assertEquals(ReportModel.CUSTOM, ReportCodes.model(id))
    }

    /** Not every 400 is about the sound. */
    @Test fun whatTheUserIsToldOfA400() {
        fun said(body: String) = io.github.stopthinkingman.kirok.network.gemini.GeminiException.Http(400, "m", ReportCodes.gemini(400, body)).messageKo
        val key = said("""{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""")
        assertTrue(key, "API 키" in key)
        val pay = said("""{"error":{"code":"payment_required"}}""")
        assertTrue(pay, "결제" in pay)
        val state = said("""{"error":{"code":"failed_precondition"}}""")
        assertTrue(state, "손상" !in state && "결제" in state)
        assertTrue("손상" in said("""{"error":{"code":"invalid_request"}}"""))
    }
}
