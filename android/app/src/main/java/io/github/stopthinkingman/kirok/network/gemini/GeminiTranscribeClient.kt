package io.github.stopthinkingman.kirok.network.gemini

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.Wire
import io.github.stopthinkingman.kirok.network.oneShot
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.PushbackInputStream

/**
 * Client for Gemini Files API (resumable upload) + Interactions API (`gemini-transcribe-1`).
 * Authentication uses only the `x-goog-api-key` header (never a URL query parameter).
 * [gate] is asked before every POST (upload start, every chunk, the transcription request): a refusal throws
 * [WifiOnlyHoldException] with nothing sent.
 */
class GeminiTranscribeClient(
    http: OkHttpClient,
    private val apiKey: () -> String,
    baseUrl: String = DEFAULT_GEMINI_BASE_URL,
    private val model: String = TRANSCRIBE_MODEL,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE,
    private val pollIntervalMs: Long = 5_000,
    private val maxPollIntervalMs: Long = 30_000,
    private val maxPollDurationMs: Long = 2 * 60 * 60 * 1000L,
    private val fileActivePollMs: Long = 2_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val gate: SendGate = SendGate.OPEN,
    /** Shared by all clients of the process: a client lives for one recording. */
    private val formats: RequestFormats = RequestFormats(),
) {
    private val http: OkHttpClient = gate.install(http)
    /** For the one request that is paid for. */
    private val once: OkHttpClient = Wire.once(this.http).build()
    private val base: HttpUrl = baseUrl.toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    init {
        require(chunkSizeBytes > 0 && chunkSizeBytes % UPLOAD_GRANULARITY == 0) {
            "chunk size must be a multiple of 256 KiB"
        }
    }

    /**
     * Full pipeline: upload → wait ACTIVE → create background interaction → poll → result.
     * The remote audio file is deleted in `finally` (under [NonCancellable]) on success, on any terminal
     * failure (interaction failed, poll timeout, auth/protocol errors) and on cancellation before an
     * interaction exists. It is kept only while a created interaction may still be running
     * (worker cancelled or a retryable error mid-poll) so that [resume] can finish and delete it, or when only
     * [gate] stood in the way: the next run passes its name as [uploaded] and continues without a new upload.
     */
    suspend fun transcribe(
        audio: AudioSource,
        options: TranscriptionOptions,
        listener: TranscribeListener = object : TranscribeListener {},
        uploaded: String? = null,
    ): Transcript {
        val job = submit(audio, options, listener, uploaded)
        listener.onInteractionCreated(job.interactionId)
        return resume(job.interactionId, job.fileName, listener)
    }

    class Submitted(val interactionId: String, val fileName: String)

    /**
     * The first half of [transcribe]: until Gemini has taken the recording on. The file is deleted here unless that has
     * happened or only the Wi-Fi was missing. [leaving]: right before the first request that may be paid for.
     */
    suspend fun submit(
        audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener, uploaded: String? = null,
        leaving: suspend () -> Unit = {},
    ): Submitted {
        var held = false
        var submitting = false
        var remote: RemoteFile? = null
        var interactionId: String? = null
        try {
            remote = uploaded?.let { existing(it, listener) }
                ?: uploadFile(audio).also { listener.onFileUploaded(it.name) }
            val active = awaitFileActive(remote)
            listener.onSubmitting()
            submitting = true
            leaving()
            interactionId = createInteraction(active, audio.mimeType, options, listener::onNotSubmitted)
            return Submitted(interactionId, remote.name)
        } catch (e: WifiOnlyHoldException) {
            held = true
            throw e
        } catch (e: GeminiException) {
            // The connection broke because Wi-Fi went away, before anything was submitted: the same wait.
            if (e is GeminiException.Network && (!submitting || !e.sent) && !gate.isOpen()) {
                held = true
                throw WifiOnlyHoldException()
            }
            throw e
        } finally {
            // While a created interaction may still be running (cancelled worker, network/timeout error) the
            // input file must stay: resume() polls it later and deletes it then.
            if (remote != null && !held && interactionId == null) deleteRemoteQuietly(remote.name, listener)
        }
    }

    /**
     * Resume after process death: poll the stored interaction only (no re-upload, no re-billing),
     * then delete the remote file once the interaction reached a terminal state (success, failure,
     * poll timeout). Cancellation / retryable errors keep it for the next resume.
     */
    suspend fun resume(
        interactionId: String,
        remoteFileName: String?,
        listener: TranscribeListener = object : TranscribeListener {},
    ): Transcript {
        var finished = false
        try {
            return pollInteraction(interactionId).also { finished = true }
        } catch (e: GeminiException) {
            if (!e.retryable) finished = true
            throw e
        } finally {
            if (finished) remoteFileName?.let { deleteRemoteQuietly(it, listener) }
        }
    }

    // ---------------------------------------------------------------- Files API

    /**
     * The file of an earlier run, or null when this key cannot see it any more (expired after 48 h: the Files API
     * answers 403 or 404) and it has to be uploaded again.
     */
    private suspend fun existing(name: String, listener: TranscribeListener): RemoteFile? = try {
        getFile(name)
    } catch (e: GeminiException) {
        if (!e.fileGone) throw e
        deleteRemoteQuietly(name, listener)
        null
    }

    /**
     * The size given with [audio] may be unknown (0) or wrong, so it never decides where the file ends: only the end of
     * the stream does. The length header is always the real length; when the two disagree nothing is finalized and the
     * upload starts over once with the counted length.
     */
    suspend fun uploadFile(audio: AudioSource): RemoteFile {
        val declared = audio.sizeBytes.takeIf { it > 0 }
        declared?.let { size -> uploadAs(audio, size)?.let { return it } }
        val counted = AudioSource.count(audio.open)
        if (counted == 0L) throw GeminiException.FileProcessingFailed("빈 오디오 파일", ReportCode.EMPTY_AUDIO)
        return uploadAs(audio, counted)
            ?: throw GeminiException.Network(IOException("보내는 동안 오디오 파일이 바뀌었습니다"))
    }

    /** Null, without a finalized file, when the stream turns out not to be [size] bytes long. */
    private suspend fun uploadAs(audio: AudioSource, size: Long): RemoteFile? {
        val startUrl = base.newBuilder().addPathSegments("upload/v1beta/files").build()
        val meta = buildJsonObject { putJsonObject("file") { put("display_name", audio.displayName) } }
        val start = Request.Builder().url(startUrl)
            .header(API_KEY_HEADER, key())
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", size.toString())
            .header("X-Goog-Upload-Header-Content-Type", audio.mimeType)
            .post(meta.toString().toRequestBody(JSON))
            .build()
        val uploadUrl = execute(start) { resp ->
            resp.header("X-Goog-Upload-URL") ?: resp.header("x-goog-upload-url")
                ?: throw GeminiException.Protocol("업로드 URL(X-Goog-Upload-URL)이 없습니다")
        }

        var offset = 0L
        var finalBody: JsonObject? = null
        PushbackInputStream(audio.open()).use { input ->
            val buf = ByteArray(chunkSizeBytes)
            while (true) {
                val n = input.readNBytes(buf, 0, chunkSizeBytes)
                val next = if (n < chunkSizeBytes) -1 else input.read()
                val last = next < 0
                if (!last) input.unread(next)
                if (if (last) offset + n != size else offset + n >= size) return null
                val chunk = buf.copyOf(n).toRequestBody(OCTET)
                val req = Request.Builder().url(uploadUrl)
                    .header(API_KEY_HEADER, key())
                    .header("X-Goog-Upload-Command", if (last) "upload, finalize" else "upload")
                    .header("X-Goog-Upload-Offset", offset.toString())
                    .post(chunk)
                    .build()
                val body = execute(req) { resp -> resp.body?.string().orEmpty() }
                offset += n
                if (last) {
                    finalBody = parseObject(body)
                    break
                }
            }
        }
        val fileObj = (finalBody?.get("file") as? JsonObject) ?: finalBody
            ?: throw GeminiException.Protocol("업로드 완료 응답이 비어 있습니다")
        return fileObj.toRemoteFile()
    }

    suspend fun getFile(name: String): RemoteFile {
        val url = base.newBuilder().addPathSegments("v1beta").addPathSegments(name.trimStart('/')).build()
        val req = Request.Builder().url(url).header(API_KEY_HEADER, key()).get().build()
        return execute(req) { parseObject(it.body?.string().orEmpty()) }.let { o ->
            ((o["file"] as? JsonObject) ?: o).toRemoteFile()
        }
    }

    suspend fun awaitFileActive(file: RemoteFile, timeoutMs: Long = 10 * 60 * 1000L): RemoteFile {
        var current = file
        val deadline = clock() + timeoutMs
        while (true) {
            when (current.state?.uppercase()) {
                null, "ACTIVE" -> return current
                "FAILED" -> throw GeminiException.FileProcessingFailed("파일 상태 FAILED (${current.name})")
            }
            if (clock() > deadline) throw GeminiException.Timeout("파일이 ACTIVE 상태가 되지 않았습니다")
            delay(fileActivePollMs)
            current = getFile(current.name).let { if (it.uri == null) it.copy(uri = current.uri) else it }
        }
    }

    suspend fun deleteFile(name: String) {
        val url = base.newBuilder().addPathSegments("v1beta").addPathSegments(name.trimStart('/')).build()
        val req = Request.Builder().url(url).header(API_KEY_HEADER, key()).delete().build()
        try {
            execute(req) { }
        } catch (e: GeminiException) {
            if (!e.fileGone) throw e // nothing left that this key could delete
        }
    }

    private suspend fun deleteRemoteQuietly(name: String, listener: TranscribeListener) {
        withContext(NonCancellable) {
            try {
                deleteFile(name)
                listener.onRemoteFileDeleted(name)
            } catch (_: Exception) {
                // Best effort; Files API also expires uploads after 48h. The caller keeps the name to retry.
            }
        }
    }

    // ---------------------------------------------------------------- Interactions API

    fun buildInteractionRequest(file: RemoteFile, mimeType: String, options: TranscriptionOptions, format: RequestFormat): JsonObject =
        buildJsonObject {
            put("model", model)
            putJsonArray("input") {
                add(buildJsonObject {
                    put("type", "audio")
                    put("uri", file.uri ?: file.name)
                    put("mime_type", file.mimeType ?: mimeType)
                })
            }
            put("background", true)
            putJsonObject("generation_config") {
                putJsonObject("transcription_config") {
                    if (format == RequestFormat.REQ_FLAT) {
                        put("mode", "verbatim")
                        putWordOptions(options)
                    } else putJsonObject("mode") {
                        put("type", "verbatim")
                        putWordOptions(options)
                    }
                    if (options.languageCodes.isNotEmpty()) {
                        put("language_codes", buildJsonArray { options.languageCodes.forEach { add(JsonPrimitive(it)) } })
                    }
                    val vocab = options.customVocabulary.take(MAX_CUSTOM_VOCABULARY)
                    if (vocab.isNotEmpty() && format != RequestFormat.REQ_NESTED) {
                        put("custom_vocabulary", buildJsonArray { vocab.forEach { add(JsonPrimitive(it)) } })
                    }
                }
            }
        }

    private fun JsonObjectBuilder.putWordOptions(options: TranscriptionOptions) {
        put("timestamp_granularities", buildJsonArray { add(JsonPrimitive("word")) })
        if (options.diarize) put("diarization_mode", "speaker")
    }

    /**
     * Tries the [formats] in order with the same uploaded file. Only a 400 leads to the next one: Gemini refused the
     * request, so there is no interaction and nothing was billed. Any other answer, and a lost connection above all
     * (the request may have arrived), ends it. When every format is refused the last 400 is thrown, which is the
     * answer to the request v0.10.1 sent. [notSent]: stopped between two formats, with every request so far refused.
     */
    suspend fun createInteraction(file: RemoteFile, mimeType: String, options: TranscriptionOptions, notSent: suspend () -> Unit = {}): String {
        val refused = mutableListOf<RequestFormat>()
        val order = formats.order(model, options.customVocabulary)
        for (format in order) {
            if (refused.isNotEmpty() && !currentCoroutineContext().isActive) withContext(NonCancellable) { notSent() }
            currentCoroutineContext().ensureActive()
            val id = try {
                postInteraction(buildInteractionRequest(file, mimeType, options, format))
            } catch (e: GeminiException.Http) {
                if (e.code != 400 || format == order.last()) throw e
                refused += format
                continue
            }
            formats.accepted(model, format, refused, options.customVocabulary)
            return id
        }
        error("no request format") // the last format returns or throws
    }

    private suspend fun postInteraction(body: JsonObject): String {
        val url = base.newBuilder().addPathSegments("v1beta/interactions").build()
        // OkHttp must never replay a paid request after a lost response.
        val payload = body.toString().toRequestBody(JSON).oneShot()
        val req = Request.Builder().url(url).header(API_KEY_HEADER, key()).post(payload).build()
        val wire = Wire()
        val obj = execute(req, once.newBuilder().eventListener(wire).build(), wire) { parseObject(it.body?.string().orEmpty()) }
        return interactionId(obj)?.takeIf { it.isNotBlank() } ?: throw GeminiException.Protocol("interaction id가 응답에 없습니다")
    }

    suspend fun getInteraction(id: String): JsonObject {
        val url = base.newBuilder().addPathSegments("v1beta/interactions")
            .addPathSegment(id.removePrefix("interactions/")).build()
        val req = Request.Builder().url(url).header(API_KEY_HEADER, key()).get().build()
        return try {
            execute(req) { parseObject(it.body?.string().orEmpty()) }
        } catch (e: GeminiException.Http) {
            throw if (e.code == 404 || e.code == 410) GeminiException.InteractionGone(e.code) else e
        }
    }

    suspend fun pollInteraction(id: String): Transcript {
        val deadline = clock() + maxPollDurationMs
        var wait = pollIntervalMs
        while (true) {
            val obj = getInteraction(id)
            val status = ((obj["status"] ?: obj["state"]) as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
            when (status) {
                "completed", "succeeded", "done", "state_succeeded" -> return TranscriptResponseParser.parse(obj).also {
                    if (it.text.isBlank() && !TranscriptResponseParser.saysNothing(obj)) throw GeminiException.Protocol("전사 결과를 찾을 수 없습니다")
                }
                "failed", "cancelled", "canceled", "expired", "state_failed" -> {
                    val err = (obj["error"] as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
                    throw GeminiException.InteractionFailed(err ?: status)
                }
            }
            if (clock() > deadline) throw GeminiException.PollTimeout("전사 폴링 시간 초과")
            delay(wait)
            wait = minOf(wait * 3 / 2, maxPollIntervalMs)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun key(): String = apiKey().trim().also {
        if (it.isEmpty()) throw GeminiException.Auth("API 키가 설정되지 않았습니다")
    }

    private suspend fun <T> execute(request: Request, by: OkHttpClient = http, wire: Wire? = null, block: (Response) -> T): T {
        gate.check(request)
        val response = try {
            by.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: WifiOnlyHoldException) {
            throw e
        } catch (e: IOException) {
            throw GeminiException.Network(e, sent = wire?.untouched != true)
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                val answer = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                throw when (resp.code) {
                    401, 403 -> GeminiException.Auth("HTTP ${resp.code}", resp.code)
                    else -> GeminiException.Http(resp.code, answer.take(500), ReportCodes.gemini(resp.code, answer))
                }
            }
            return try { block(resp) } catch (e: IOException) { throw GeminiException.Network(e) }
        }
    }

    private fun parseObject(body: String): JsonObject = try {
        if (body.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw GeminiException.Protocol("JSON 해석 실패")
    }

    private fun JsonObject.toRemoteFile(): RemoteFile {
        fun s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
        val name = s("name") ?: throw GeminiException.Protocol("file.name이 없습니다")
        return RemoteFile(name = name, uri = s("uri"), mimeType = s("mimeType") ?: s("mime_type"), state = s("state"))
    }

    private fun interactionId(o: JsonObject): String? =
        listOf("id", "name", "interaction_id").firstNotNullOfOrNull { (o[it] as? JsonPrimitive)?.contentOrNull }

    companion object {
        const val API_KEY_HEADER = "x-goog-api-key"
        const val UPLOAD_GRANULARITY = 256 * 1024
        const val DEFAULT_CHUNK_SIZE = 32 * UPLOAD_GRANULARITY // 8 MiB
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
    }
}
