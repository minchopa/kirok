package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.stt.GeminiEngineAdapter
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiEngineParityTest {
    @Test fun directAndAdaptedRequestsMatch() = runBlocking {
        MockWebServer().use { server ->
            val client = GeminiTranscribeClient(OkHttpClient(), { "test" }, server.url("/").toString(), pollIntervalMs = 1)
            suspend fun run(adapt: Boolean): List<Any> {
                server.enqueue(MockResponse().setHeader("X-Goog-Upload-URL", server.url("/session")).setBody("{}"))
                server.enqueue(MockResponse().setBody("""{"file":{"name":"files/a","uri":"https://example.invalid/files/a","mimeType":"audio/wav","state":"ACTIVE"}}"""))
                server.enqueue(MockResponse().setBody("""{"id":"abc","status":"in_progress"}"""))
                server.enqueue(MockResponse().setBody("""{"status":"completed","outputs":[{"type":"text","text":"hello"}]}"""))
                server.enqueue(MockResponse().setBody("{}"))
                val events = mutableListOf<String>()
                val listener = object : TranscribeListener {
                    override suspend fun onSubmitting() { events += "submit" }
                    override suspend fun onFileUploaded(remoteFileName: String) { events += remoteFileName }
                    override suspend fun onInteractionCreated(interactionId: String) { events += interactionId }
                    override suspend fun onRemoteFileDeleted(remoteFileName: String) { events += "delete $remoteFileName" }
                }
                val options = TranscriptionOptions(3000)
                val result = if (adapt) GeminiEngineAdapter(client).transcribe(sampleAudio, options, listener)
                    else client.transcribe(AudioSource("audio.wav", "audio/wav", 3, sampleAudio.open), options, listener)
                val requests = List(5) {
                    val req = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
                    listOf(req.method, req.path, req.headers.toMultimap(), req.body.readUtf8())
                }
                check("010-1234-5678" !in requests.toString() && sampleAudio.displayName !in requests.toString())
                check("audio.wav" in requests.first().toString())
                return listOf(result, events, requests)
            }
            assertEquals(run(false), run(true))
        }
    }
}
