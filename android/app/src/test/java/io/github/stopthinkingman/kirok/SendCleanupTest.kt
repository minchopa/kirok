package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.sweepSends
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.*
import io.github.stopthinkingman.kirok.worker.RetryBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** What was made for sending is gone however it ends: the converted copy on the phone, and the file on Gemini. */
class SendCleanupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val http = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
    private fun File.count() = walkTopDown().count { it.isFile }

    private val good = java.io.ByteArrayOutputStream().also { o ->
        OggOpusWriter(o, 312, 16_000, 7).apply { repeat(4) { packet(ByteArray(60) { i -> if (i == 0) 0x48 else 1 }) } }.finish(3 * 960L)
    }.toByteArray()
    private val m4a = AudioSource("a.m4a", "audio/mp4", 3) { "abc".byteInputStream() }

    @Test fun theConvertedCopy() = runBlocking {
        for (provider in listOf(MaiProvider.OPENROUTER, MaiProvider.AZURE)) for (end in listOf("ok", "500", "400", "lost", "unreadable", "stopped")) MockWebServer().use { server ->
            val dir = tmp.newFolder()
            val there = CompletableDeferred<Int>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    there.complete(dir.count())
                    return when (end) {
                        "ok" -> MockResponse().setBody(if (provider == MaiProvider.AZURE) """{"combinedPhrases":[{"text":"안녕하세요"}],"phrases":[]}""" else """{"text":"안녕하세요"}""")
                        "lost" -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        "unreadable" -> MockResponse().setBody("<html>")
                        "stopped" -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                        else -> MockResponse().setResponseCode(end.toInt())
                    }
                }
            }
            val c = MaiTranscribeClient(http, "k", provider, "https://speech.cognitiveservices.azure.com",
                AudioPreparer(dir) { _, out -> out.writeBytes(good); 960 }, server.url("/").toString().trimEnd('/'))
            val run = async(Dispatchers.IO) { runCatching { c.transcribe(m4a, TranscriptionOptions(5000), object : TranscribeListener {}) } }
            assertEquals("$provider $end: only the copy that is being sent", 1, there.await())
            if (end == "stopped") run.cancelAndJoin() else assertEquals("$provider $end", end == "ok", run.await().isSuccess)
            assertEquals("$provider $end", 0, dir.count())
        }
    }

    @Test fun stoppedWhileItIsConverted() = runBlocking {
        val dir = tmp.newFolder()
        val begun = CompletableDeferred<Unit>()
        val preparer = AudioPreparer(dir) { _, out -> out.writeBytes(good); begun.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        val run = async(Dispatchers.IO) { preparer.withAudio(m4a) { error("not sent") } }
        begun.await()
        assertEquals(2, dir.count())
        run.cancelAndJoin()
        assertEquals(0, dir.count())
    }

    /** Before Gemini has taken the recording on. Afterwards the file has to stay until the result is there: [EngineSendsTest]. */
    @Test fun theFileOnGemini() = runBlocking {
        for (end in listOf("ok", "500", "400", "lost", "unreadable", "stopped")) MockWebServer().use { server ->
            val files = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            val there = CompletableDeferred<Int>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path!!.substringBefore('?')
                    return when {
                        path == "/upload/v1beta/files" -> MockResponse().setHeader("X-Goog-Upload-URL", server.url("/chunk").toString())
                        path == "/chunk" -> { files += "files/f"; MockResponse().setBody("""{"file":{"name":"files/f","uri":"u","state":"ACTIVE"}}""") }
                        request.method == "DELETE" -> { files -= path.removePrefix("/v1beta/"); MockResponse().setBody("{}") }
                        path.startsWith("/v1beta/interactions/") -> MockResponse().setBody("""{"status":"completed","output_text":"안녕하세요"}""")
                        else -> {
                            there.complete(files.size)
                            when (end) {
                                "ok" -> MockResponse().setBody("""{"id":"int-1"}""")
                                "lost" -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                                "unreadable" -> MockResponse().setBody("<html>")
                                "stopped" -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                                else -> MockResponse().setResponseCode(end.toInt())
                            }
                        }
                    }
                }
            }
            val g = GeminiTranscribeClient(http, { "k" }, server.url("/").toString(), pollIntervalMs = 1, maxPollIntervalMs = 1)
            val run = async(Dispatchers.IO) { runCatching { g.transcribe(m4a, TranscriptionOptions(5000)) } }
            assertEquals(end, 1, there.await())
            if (end == "stopped") run.cancelAndJoin() else assertEquals(end, end == "ok", run.await().isSuccess)
            assertEquals(end, emptySet<String>(), files.toSet())
        }
    }

    /** The files about a recording: each engine has its own, and all of them go with the recording. */
    @Test fun theFilesAboutARecording() = runBlocking {
        val dir = tmp.newFolder()
        val sends = SendStore(File(dir, "sends")); val retries = RetryBook(File(dir, "retry"))
        for (id in 1L..2L) {
            for (e in SendStore.ENGINES) sends.start(id, SendHead(bytes = 1, durationMs = 1, model = "$e", terms = emptyList()), e)
            retries.failed(id, 0)
        }
        for (e in SendStore.ENGINES) assertEquals("another engine leaves it alone", "$e", sends.progress(1, e)!!.head.model)
        val rows = mapOf(2L to RecordingEntity(id = 2, mediaUri = "content://m/2", displayName = "a", source = RecordingSource.VOICE,
            sizeBytes = 1, durationMs = 1, dateAddedSec = 1, state = RecordingState.RETRYING))
        sweepSends(sends.ids() + retries.ids(), { rows[it] }) { sends.delete(it); retries.clear(it) }
        assertTrue(dir.walkTopDown().filter { it.isFile }.all { it.name.startsWith("2") })
        assertEquals(SendStore.ENGINES.size + 1, dir.count())
    }
}
