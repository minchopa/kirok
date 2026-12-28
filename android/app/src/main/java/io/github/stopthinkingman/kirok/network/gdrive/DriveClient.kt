package io.github.stopthinkingman.kirok.network.gdrive

import io.github.stopthinkingman.kirok.data.gdrive.DriveAuth
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Google Drive REST v3 via OkHttp (§4.4): resumable upload in 8MiB chunks, paginated listing, Range download and
 * delete. Authorization comes from [DriveAuth]; the token, Authorization header and resumable session URI are never
 * logged or put into exception messages. Base URLs and the sleep function are constructor arguments so MockWebServer
 * and tests can replace them.
 *
 * `gate` is asked before every POST and PUT (folder, session start, chunk, session status), again after each backoff,
 * token refresh and OkHttp resend: a refusal throws [WifiOnlyHoldException] with nothing sent.
 */
interface DriveStore {
    /** Current auth state (the engine's first gate: NeedsUser → NeedsReconnect, Unavailable → Unavailable(reason)). */
    suspend fun tokenState(): TokenResult
    suspend fun account(): String
    suspend fun list(q: String, space: String = "drive"): List<DriveFile>
    /** `files.get` metadata (id, trashed, parents, appProperties); null when Drive answers 404 (gone or no access). */
    suspend fun getFile(id: String): DriveFile?
    suspend fun createFolder(name: String, parent: String?, props: Map<String, String>): String
    suspend fun startUpload(meta: UploadMeta, size: Long): String
    /** New contents for the file [id]; the rest as [startUpload]. */
    suspend fun startUpdate(id: String, meta: UploadMeta, size: Long): String = throw UnsupportedOperationException()
    suspend fun uploadFrom(
        sessionUri: String, file: File, offset: Long = 0L, deadlineMs: Long = Long.MAX_VALUE,
        canContinue: suspend () -> Boolean = { true },
    ): UploadOutcome
    suspend fun uploadStatus(sessionUri: String, size: Long): UploadStatus
    suspend fun download(id: String, dest: File, have: Long = if (dest.isFile) dest.length() else 0L): Long
    suspend fun delete(id: String)
}

class DriveClient(
    http: OkHttpClient,
    private val auth: DriveAuth,
    private val apiBase: String = DEFAULT_API_BASE,
    private val uploadBase: String = DEFAULT_UPLOAD_BASE,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val backoffBaseMs: Long = 500L,
    private val maxRetries: Int = 3,
    private val gate: SendGate = SendGate.OPEN,
    private val chunkSize: Long = CHUNK_SIZE,
) : DriveStore {
    private val http: OkHttpClient = gate.install(http).newBuilder()
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

    override suspend fun tokenState(): TokenResult = auth.token()

    private suspend fun currentToken(): String = when (val t = auth.token()) {
        is TokenResult.Ok -> t.token
        is TokenResult.NeedsUser -> throw DriveException.NeedsReconnect()
        is TokenResult.Unavailable -> throw DriveException.Unavailable(t.reason)
    }

    // ---- general calls (auth, 401 retry, quota, rate-limit / 5xx backoff)

    private suspend fun <T> call(req: Request, onResponse: suspend (Response) -> T): T {
        var token = currentToken()
        var authRetried = false
        var attempt = 0
        while (true) {
            val authed = req.newBuilder().header("Authorization", "Bearer $token").build()
            gate.check(authed)
            val resp = try {
                http.newCall(authed).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: WifiOnlyHoldException) {
                throw e
            } catch (e: IOException) {
                throw DriveException.Offline(e)
            }
            var retry = false
            var nextToken: String? = null
            var result: T? = null
            try {
                val code = resp.code
                when {
                    code == 401 -> {
                        if (authRetried) throw DriveException.NeedsReconnect()
                        authRetried = true
                        try { auth.invalidate(token) } catch (_: Exception) { }
                        nextToken = currentToken()
                        retry = true
                    }
                    code == 403 || code == 429 || code in 500..599 -> {
                        val reason = errorReason(resp)
                        if (code == 403 && reason == "storageQuotaExceeded") throw DriveException.QuotaFull()
                        val retryable = code == 429 || code >= 500 || reason in RETRYABLE_REASONS
                        if (retryable && attempt < maxRetries) {
                            attempt++
                            sleep(backoffBaseMs shl (attempt - 1))
                            retry = true
                        } else {
                            throw DriveException.Api(code, reason)
                        }
                    }
                    else -> result = onResponse(resp)
                }
            } finally {
                resp.close()
            }
            if (retry) {
                nextToken?.let { token = it }
                continue
            }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
    }

    private fun errorReason(resp: Response): String? {
        val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
        for (k in KNOWN_REASONS) if (text.contains(k)) return k
        val env = runCatching { json.decodeFromString(DriveErrorBody.serializer(), text).error }.getOrNull() ?: return null
        val reasons = env.errors.map { it.reason } + listOfNotNull(env.status, env.message)
        for (k in KNOWN_REASONS) if (reasons.any { it.contains(k) }) return k
        return env.errors.firstOrNull()?.reason?.takeIf { it.isNotBlank() }
            ?: env.status.takeIf { it.isNotBlank() }
    }

    private fun apiFrom(resp: Response): DriveException = when (resp.code) {
        401 -> DriveException.NeedsReconnect()
        403 -> if (errorReason(resp) == "storageQuotaExceeded") DriveException.QuotaFull() else DriveException.Api(403, errorReason(resp))
        else -> DriveException.Api(resp.code, errorReason(resp))
    }

    private fun baseUrl(base: String): HttpUrl =
        base.trimEnd('/').toHttpUrlOrNull() ?: throw DriveException.Protocol("bad_url")

    private fun url(base: String, path: String, query: Map<String, String> = emptyMap()): HttpUrl {
        val b = (base.trimEnd('/') + "/" + path.trimStart('/')).toHttpUrlOrNull() ?: throw DriveException.Protocol("bad_url")
        if (query.isEmpty()) return b
        return b.newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
    }

    // ---- endpoints

    override suspend fun account(): String {
        val u = url(apiBase, "/about", mapOf("fields" to "user(emailAddress)"))
        val text = call(Request.Builder().url(u).get().build()) { r ->
            if (!r.isSuccessful) throw apiFrom(r)
            r.body?.string().orEmpty()
        }
        val about = runCatching { json.decodeFromString(DriveAbout.serializer(), text) }.getOrElse { throw DriveException.Protocol("bad_about") }
        return about.user?.emailAddress.orEmpty()
    }

    override suspend fun list(q: String, space: String): List<DriveFile> {
        val out = ArrayList<DriveFile>()
        var pageToken: String? = null
        do {
            val params = linkedMapOf(
                "q" to q, "spaces" to space, "pageSize" to "1000",
                "fields" to "nextPageToken,files(id,name,size,createdTime,parents,trashed,appProperties)",
            )
            pageToken?.let { params["pageToken"] = it }
            val u = url(apiBase, "/files", params)
            val text = call(Request.Builder().url(u).get().build()) { r ->
                if (!r.isSuccessful) throw apiFrom(r)
                r.body?.string().orEmpty()
            }
            val page = runCatching { json.decodeFromString(DriveFileList.serializer(), text) }
                .getOrElse { throw DriveException.Protocol("bad_list") }
            out += page.files
            pageToken = page.nextPageToken?.takeIf { it.isNotBlank() }
        } while (pageToken != null)
        return out
    }

    override suspend fun getFile(id: String): DriveFile? {
        if (id.isBlank()) return null
        val u = baseUrl(apiBase).newBuilder().addPathSegment("files").addPathSegment(id)
            .addQueryParameter("fields", "id,name,trashed,parents,appProperties").build()
        val text = call(Request.Builder().url(u).get().build()) { r ->
            if (r.code == 404) return@call null
            if (!r.isSuccessful) throw apiFrom(r)
            r.body?.string().orEmpty()
        } ?: return null
        return runCatching { json.decodeFromString(DriveFile.serializer(), text) }
            .getOrElse { throw DriveException.Protocol("bad_file") }
    }

    override suspend fun createFolder(name: String, parent: String?, props: Map<String, String>): String {
        val meta = UploadMeta(
            name = name,
            parents = parent?.let { listOf(it) },
            appProperties = props,
            mimeType = FOLDER_MIME,
        )
        val u = url(apiBase, "/files", mapOf("fields" to "id"))
        val req = Request.Builder().url(u).post(json.encodeToString(UploadMeta.serializer(), meta).toRequestBody(JSON)).build()
        val text = call(req) { r ->
            if (!r.isSuccessful) throw apiFrom(r)
            r.body?.string().orEmpty()
        }
        val id = runCatching { json.decodeFromString(UploadedFile.serializer(), text).id }.getOrNull()
        if (id.isNullOrBlank()) throw DriveException.Protocol("bad_folder")
        return id
    }

    override suspend fun startUpload(meta: UploadMeta, size: Long): String =
        startSession(Request.Builder().url(url(uploadBase, "/files", mapOf("uploadType" to "resumable"))), "POST", meta, size)

    override suspend fun startUpdate(id: String, meta: UploadMeta, size: Long): String =
        startSession(Request.Builder().url(url(uploadBase, "/files/$id", mapOf("uploadType" to "resumable"))), "PATCH", meta, size)

    private suspend fun startSession(to: Request.Builder, method: String, meta: UploadMeta, size: Long): String {
        val req = to.method(method, json.encodeToString(UploadMeta.serializer(), meta).toRequestBody(JSON))
            .header("X-Upload-Content-Length", size.toString())
            .build()
        return call(req) { r ->
            if (!r.isSuccessful) throw apiFrom(r)
            val location = r.header("Location")?.takeIf { it.isNotBlank() }
            location ?: throw DriveException.Protocol("missing_location")
        }
    }

    private sealed class ChunkReply {
        data class Done(val fileId: String) : ChunkReply()
        data class Next(val offset: Long, val stop: Boolean = false) : ChunkReply()
        object Expired : ChunkReply()
    }

    override suspend fun uploadFrom(
        sessionUri: String, file: File, offset: Long, deadlineMs: Long, canContinue: suspend () -> Boolean,
    ): UploadOutcome {
        val session = sessionUri.toHttpUrlOrNull() ?: throw DriveException.Protocol("bad_session")
        val total = file.length()
        var pos = offset.coerceIn(0L, total)
        var failures = 0
        while (true) {
            if (!canContinue() || System.currentTimeMillis() > deadlineMs) return UploadOutcome.Incomplete(pos)
            if (pos >= total) {
                return when (val st = uploadStatus(sessionUri, total)) {
                    is UploadStatus.Complete -> UploadOutcome.Done(st.fileId.orEmpty(), total)
                    is UploadStatus.Resume -> if (st.offset >= total) UploadOutcome.Done("", total) else { pos = st.offset; UploadOutcome.Incomplete(pos) }
                    UploadStatus.Expired -> UploadOutcome.Expired
                }
            }
            val end = minOf(pos + chunkSize, total)
            val len = (end - pos).toInt()
            val body = object : RequestBody() {
                override fun contentType() = OCTET
                override fun contentLength(): Long = len.toLong()
                override fun writeTo(sink: BufferedSink) {
                    FileInputStream(file).use { fis ->
                        var skipped = 0L
                        while (skipped < pos) {
                            val s = fis.skip(pos - skipped)
                            if (s <= 0) throw IOException("eof")
                            skipped += s
                        }
                        val buf = ByteArray(64 * 1024)
                        var left = len
                        while (left > 0) {
                            val n = fis.read(buf, 0, minOf(buf.size, left))
                            if (n < 0) throw IOException("eof")
                            sink.write(buf, 0, n)
                            left -= n
                        }
                    }
                }
            }
            val req = Request.Builder().url(session)
                .put(body)
                .header("Content-Range", "bytes $pos-${end - 1}/$total")
                .header("Content-Type", OCTET.toString())
                .build()
            val reply = try {
                call(req) { r ->
                    when (r.code) {
                        200, 201 -> {
                            val id = runCatching { json.decodeFromString(UploadedFile.serializer(), r.body?.string().orEmpty()).id }.getOrNull().orEmpty()
                            ChunkReply.Done(id)
                        }
                        308 -> {
                            val next = rangeEnd(r.header("Range"))?.plus(1)
                            if (next == null) ChunkReply.Next(pos, stop = true) else ChunkReply.Next(next)
                        }
                        404 -> ChunkReply.Expired
                        else -> throw apiFrom(r)
                    }
                }
            } catch (e: DriveException.Offline) {
                if (++failures > MAX_OFFLINE_RECOVERIES) throw e
                when (val st = uploadStatus(sessionUri, total)) {
                    is UploadStatus.Resume -> {
                        if (st.offset <= pos) throw e
                        pos = st.offset.coerceAtMost(total)
                        continue
                    }
                    is UploadStatus.Complete -> return UploadOutcome.Done(st.fileId.orEmpty(), total)
                    UploadStatus.Expired -> return UploadOutcome.Expired
                }
            }
            failures = 0
            when (reply) {
                is ChunkReply.Done -> return UploadOutcome.Done(reply.fileId, total)
                is ChunkReply.Expired -> return UploadOutcome.Expired
                is ChunkReply.Next -> {
                    if (reply.stop) return UploadOutcome.Incomplete(pos)
                    val next = reply.offset.coerceAtMost(total)
                    if (next <= pos) return UploadOutcome.Incomplete(pos)
                    pos = next
                }
            }
        }
    }

    override suspend fun uploadStatus(sessionUri: String, size: Long): UploadStatus {
        val session = sessionUri.toHttpUrlOrNull() ?: throw DriveException.Protocol("bad_session")
        val empty = ByteArray(0).toRequestBody(null)
        val req = Request.Builder().url(session)
            .put(empty)
            .header("Content-Range", "bytes */$size")
            .build()
        return call(req) { r ->
            when (r.code) {
                308 -> UploadStatus.Resume(rangeEnd(r.header("Range"))?.plus(1) ?: 0L)
                200, 201 -> {
                    val id = runCatching { json.decodeFromString(UploadedFile.serializer(), r.body?.string().orEmpty()).id }.getOrNull()
                    UploadStatus.Complete(id?.takeIf { it.isNotBlank() }, size)
                }
                404 -> UploadStatus.Expired
                else -> throw apiFrom(r)
            }
        }
    }

    override suspend fun download(id: String, dest: File, have: Long): Long {
        dest.parentFile?.mkdirs()
        var start = have.coerceAtLeast(0L)
        var restarted = false
        while (true) {
            val u = baseUrl(apiBase).newBuilder()
                .addPathSegment("files").addPathSegment(id)
                .addQueryParameter("alt", "media")
                .build()
            val b = Request.Builder().url(u).get()
            if (start > 0) b.header("Range", "bytes=$start-")
            val got = call(b.build()) { r ->
                if (r.code == 416 && start > 0) return@call -1L
                if (!r.isSuccessful) throw apiFrom(r)
                val append = r.code == 206 && start > 0
                try {
                    FileOutputStream(dest, append).use { out ->
                        val input = r.body?.byteStream() ?: throw DriveException.Protocol("empty_body")
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                } catch (e: DriveException) {
                    throw e
                } catch (e: IOException) {
                    throw DriveException.Offline(e)
                }
                dest.length()
            }
            if (got >= 0) return got
            if (restarted) throw DriveException.Api(416, null)
            restarted = true
            start = 0L
            dest.delete()
        }
    }

    override suspend fun delete(id: String) {
        val u = baseUrl(apiBase).newBuilder().addPathSegment("files").addPathSegment(id).build()
        call(Request.Builder().url(u).delete().build()) { r ->
            if (!r.isSuccessful && r.code != 404) throw apiFrom(r)
        }
    }

    private fun rangeEnd(range: String?): Long? {
        val v = range?.trim()?.removePrefix("bytes=") ?: return null
        val parts = v.split("-")
        if (parts.size != 2) return null
        return parts[1].trim().toLongOrNull()
    }

    companion object {
        const val DEFAULT_API_BASE = "https://www.googleapis.com/drive/v3"
        const val DEFAULT_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        /** 256KiB multiple (32 blocks). */
        const val CHUNK_SIZE = 8L * 1024 * 1024
        const val MAX_OFFLINE_RECOVERIES = 5
        private val RETRYABLE_REASONS = listOf("rateLimitExceeded", "userRateLimitExceeded", "backendError")
        private val KNOWN_REASONS = listOf("storageQuotaExceeded", "rateLimitExceeded", "userRateLimitExceeded", "backendError")
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
    }
}
