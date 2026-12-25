package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.report.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** What each failure of a transcription with MAI becomes in a report; what is shown, billed and tried again stays as in v0.11.2. */
class ReportMaiTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    @Before fun start() = server.start()
    @After fun stop() { runCatching { server.shutdown() } }

    private fun client(azure: Boolean, endpoint: String = "https://speech.cognitiveservices.azure.com", encode: (suspend (File, File) -> Long)? = null, base: String = server.url("/").toString().trimEnd('/')) =
        MaiTranscribeClient(OkHttpClient(), "tok-123", if (azure) MaiProvider.AZURE else MaiProvider.OPENROUTER, endpoint, AudioPreparer(tmp.root, instead = encode), base)

    private val converted = AudioSource("a.m4a", "audio/mp4", 3) { "abc".byteInputStream() }

    private fun fail(c: MaiTranscribeClient, audio: AudioSource = sampleAudio, ms: Long = 5000): EngineException = runBlocking {
        runCatching { c.transcribe(audio, TranscriptionOptions(ms), Submission()) }.exceptionOrNull() as EngineException
    }

    /** As the worker reports it. */
    private fun reported(e: EngineException, model: ReportModel = ReportModel.MAI_TRANSCRIBE_2_5): String? =
        ReportCodes.transcribe(e).let { ReportPolicy.decide(ReportDomain.TRANSCRIBE_MAI, it.code, it.httpStatus, e, model)?.wire }

    private fun answer(code: Int, body: String, azure: Boolean = false): EngineException {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
        return fail(client(azure)).also { assertEquals(code, it.code) }
    }

    @Test fun answersOfTheServer() {
        for (azure in listOf(false, true)) {
            val bad = answer(400, """{"error":{"message":"Provider returned error","metadata":{"provider_code":"invalid_audio"}}}""", azure)
            assertEquals("invalid_audio", reported(bad))
            assertEquals("the sound was made here, whatever the model", "invalid_audio", reported(bad, ReportModel.CUSTOM))
            assertTrue(bad.messageKo, bad.messageKo.startsWith("MAI가 이 녹음의 오디오 형식을 읽지 못했습니다 (400)."))
            assertEquals(Billing.NOT_BILLED, bad.billing)
            for (n in listOf(401, 402, 403, 429)) assertNull("$n", reported(answer(n, "{}", azure)))
            for (n in listOf(500, 502, 503)) assertEquals("http_5xx", reported(answer(n, "invalid_audio", azure)))
            assertEquals("timeout", reported(answer(408, "", azure)))
            assertEquals("body_too_large", reported(answer(413, "", azure)))
        }
        assertEquals("bad_request", reported(answer(400, "{}"))); assertEquals("not_found", reported(answer(404, "{}")))
        assertNull("an address the user typed", reported(answer(400, "{}", azure = true))); assertNull(reported(answer(404, "{}", azure = true)))
        assertNull("a model the user typed", reported(answer(400, "{}"), ReportModel.CUSTOM))
    }

    @Test fun anAnswerThatCannotBeReadOrNeverCame() {
        server.enqueue(MockResponse().setBody("{broken"))
        val unread = fail(client(false))
        assertEquals("bad_response", reported(unread)); assertNull("200 is left out", ReportSamples.builder().error(ReportDomain.TRANSCRIBE_MAI, unread.reportCode, unread.code, unread, null).httpStatus); assertTrue(unread.cause != null)
        assertEquals(Billing.UNKNOWN, unread.billing); assertEquals(false, unread.retryable)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val lost = fail(client(false))
        assertEquals(ReportCode.LOST_RESPONSE, lost.reportCode); assertTrue(lost.cause is IOException); assertNull(reported(lost))
        assertEquals(MaiErrors.LOST, lost.messageKo); assertEquals(Billing.UNKNOWN, lost.billing)
        val port = server.port; server.shutdown()
        val off = fail(client(false, base = "http://127.0.0.1:$port"))
        assertEquals(ReportCode.OFFLINE, off.reportCode); assertTrue(off.retryable && off.cause is IOException); assertNull(reported(off))
        val resumed = runBlocking { runCatching { client(false).resume("mai:x", null, Submission()) }.exceptionOrNull() as EngineException }
        assertEquals(ReportCode.LOST_RESPONSE, resumed.reportCode); assertNull("ended between sending and receiving", reported(resumed))
    }

    @Test fun beforeAnythingIsSent() {
        assertNull(reported(fail(client(true, endpoint = "https://example.com")).also { assertEquals(ReportCode.BAD_ENDPOINT, it.reportCode) }))
        assertNull(reported(fail(client(false), ms = Long.MAX_VALUE).also { assertEquals(ReportCode.TOO_LONG, it.reportCode) }))
        assertNull(reported(fail(client(false), AudioSource("a.m4a", "audio/mp4", AudioCopy.MAX_BYTES + 1) { error("opened") }).also { assertEquals(ReportCode.AUDIO_TOO_LARGE, it.reportCode) }))
        assertEquals(0, server.requestCount)
    }

    /** The conversion is work of the phone: a failure to read or write is reported too. */
    @Test fun theConversion() {
        fun convert(encode: suspend (File, File) -> Long) = fail(client(false, encode = encode), converted)
        assertEquals("convert_invalid", reported(convert { _, out -> out.writeText("not an Ogg file"); 960 }))
        for (e in listOf(IOException("x"), IllegalStateException("x"))) {
            val failed = convert { _, _ -> throw e }
            assertEquals("convert_failed", reported(failed)); assertEquals(e, failed.cause)
            assertEquals("${AudioPreparer.FAILED} (${e.javaClass.simpleName})", failed.messageKo)
        }
        assertEquals("empty_audio", reported(convert { _, _ -> throw EngineException(AudioPreparer.EMPTY, reportCode = ReportCode.EMPTY_AUDIO) }))
        assertEquals("unsupported_pcm", reported(runCatching { DecodedPcm.shorts(java.nio.ByteBuffer.allocate(4), 0, 4, 3) }.exceptionOrNull() as EngineException))
        val full = runCatching { AudioCopy.copy("abc".byteInputStream(), java.io.ByteArrayOutputStream(), freeBytes = { 1 }) }.exceptionOrNull() as EngineException
        assertEquals(ReportCode.NO_SPACE, full.reportCode); assertNull(reported(full))
        assertEquals(0, server.requestCount)
    }

    /** A crash of the decoder, which is native code, has to be told from others at the next start. */
    @Test fun theStageOfTheConversion() {
        val dir = File(tmp.root, "reports"); val r = ReportSamples.reports(dir); r.turnOn()
        fun stage() = ReportStage.entries[File(dir, "stage").readBytes().single().toInt()]
        var during: ReportStage? = null
        ReportSamples.installed(r) { fail(client(false, encode = { _, _ -> during = stage(); throw IOException("x") }), converted) }
        assertEquals(ReportStage.AUDIO_DECODE, during); assertEquals(ReportStage.IDLE, stage())
    }

    /** The same for a recording that is cut. */
    @Test fun thePieces() {
        fun cut(decode: suspend (File, (Short) -> Unit) -> Unit, encode: suspend (File, suspend ((Short) -> Unit) -> Unit) -> Long = { _, _ -> error("not reached") }, bytes: Long = 3) = runBlocking {
            runCatching { SplitAudio(tmp.root, decode, encode).plan(1, AudioSource("a.m4a", "audio/mp4", bytes) { "abc".byteInputStream() }) }.exceptionOrNull() as EngineException
        }
        val sound: suspend (File, (Short) -> Unit) -> Unit = { _, emit -> repeat(16_000) { emit(1000) } }
        for (e in listOf(IOException("x"), IllegalStateException("x"))) {
            val failed = cut({ _, _ -> throw e })
            assertEquals("convert_failed", reported(failed)); assertEquals(e, failed.cause)
            assertEquals("${AudioPreparer.FAILED} (${e.javaClass.simpleName})", failed.messageKo)
        }
        assertEquals("empty_audio", reported(cut({ _, _ -> })))
        assertEquals("convert_invalid", reported(cut(sound, { f, feed -> var n = 0L; feed { n++ }; f.writeText("not an Ogg file"); n })))
        assertEquals("the encoder lost some", "convert_failed", reported(cut(sound, { _, feed -> feed { }; 1 })))
        assertNull(reported(cut(sound, bytes = AudioCopy.MAX_BYTES + 1).also { assertEquals(ReportCode.AUDIO_TOO_LARGE, it.reportCode) }))
    }
}
