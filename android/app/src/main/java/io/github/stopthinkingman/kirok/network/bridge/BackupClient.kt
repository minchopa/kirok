package io.github.stopthinkingman.kirok.network.bridge

import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * kirok-bridge v0.5.0 backup endpoints (BACKUP_PLAN §5). Bodies are streamed (never held in memory), every PUT carries
 * its real Content-Length and `Expect: 100-continue` so the bridge can refuse (exists / too large / busy / quota)
 * before a byte of audio leaves the phone. Uploads are serial; `429 busy` is retried after `Retry-After`.
 *
 * [sendAllowed] (Wi-Fi-only rule) is asked before every POST and PUT — the check, every blob and the commit — so without
 * Wi-Fi nothing is sent at all. Downloads (restore) and [deleteSet] carry no content and are not gated.
 */
class BackupClient(
    http: OkHttpClient,
    private val baseUrl: String?,
    private val token: String?,
    private val sendAllowed: suspend () -> Boolean = { true },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val maxBusyRetries: Int = 6,
) {
    /** Long bodies over Tailscale: 10-minute read/write, no call timeout (the worker's own limit applies). */
    private val sendGate = SendGate(sendAllowed)
    private val http: OkHttpClient = sendGate.install(http).newBuilder()
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class Missing(val objects: List<String>, val audio: List<String>) {
        val isEmpty: Boolean get() = objects.isEmpty() && audio.isEmpty()
    }

    enum class Put { CREATED, EXISTS }

    sealed class Commit {
        data class Committed(val replaced: Boolean, val usageBytes: Long) : Commit()
        data class MissingBlobs(val missing: Missing) : Commit()
        data class SuspiciousShrink(val previous: Int, val current: Int) : Commit()
    }

    data class SnapshotInfo(val id: String, val createdAt: String, val recordings: Int, val tombstones: Int, val audio: Int, val bytes: Long, val appVersion: String)
    data class SetInfo(val deviceId: String, val deviceName: String, val snapshots: List<SnapshotInfo>)
    data class Listing(val sets: List<SetInfo>, val usageBytes: Long, val limitBytes: Long)

    private suspend fun gate() { if (!sendAllowed()) throw BridgeException.WifiOnlyHold() }

    internal fun base(): HttpUrl {
        val u = baseUrl?.trim()?.trimEnd('/')?.plus("/")?.toHttpUrlOrNull()
        if (u == null || token.isNullOrBlank()) throw BridgeException.NotConfigured()
        return u
    }

    private fun url(vararg segments: String): HttpUrl.Builder =
        base().newBuilder().addPathSegments("v1/backups").also { b -> segments.forEach { b.addPathSegment(it) } }

    // ---- upload

    /** Hashes the bridge does not have yet. Lists are sent in chunks of [MAX_CHECK]. */
    suspend fun check(objects: Collection<String>, audio: Collection<String>): Missing {
        val o = objects.distinct(); val a = audio.distinct()
        val mo = ArrayList<String>(); val ma = ArrayList<String>()
        var i = 0
        while (i < maxOf(o.size, a.size) || i == 0) {
            val oc = o.drop(i).take(MAX_CHECK); val ac = a.drop(i).take(MAX_CHECK)
            gate()
            val body = buildJsonObject {
                putJsonArray("objects") { oc.forEach { add(it) } }
                putJsonArray("audio") { ac.forEach { add(it) } }
            }.toString().toRequestBody(JSON)
            val obj = call(Request.Builder().url(url("objects", "check").build()).post(body).build())
            mo += obj.strings("missing_objects"); ma += obj.strings("missing_audio")
            i += MAX_CHECK
            if (i >= maxOf(o.size, a.size)) break
        }
        return Missing(mo, ma)
    }

    suspend fun putObject(sha: String, file: File): Put = put("objects", sha, file.length()) { file.inputStream() }

    /** One audio file; [open] is re-opened on a `429 busy` retry. [audioAllowed]: the audio's own Wi-Fi-only switch. */
    suspend fun putAudio(sha: String, length: Long, audioAllowed: suspend () -> Boolean = { true }, open: () -> InputStream): Put =
        put("audio", sha, length, SendGate(audioAllowed), open)

    private suspend fun put(
        kind: String, sha: String, length: Long, ownGate: SendGate? = null, open: () -> InputStream,
    ): Put {
        require(BackupFormat.isHash(sha))
        val body = object : RequestBody() {
            override fun contentType(): MediaType = OCTET
            override fun contentLength(): Long = length
            override fun writeTo(sink: BufferedSink) { open().source().use { sink.writeAll(it) } }
        }
        val req = Request.Builder().url(url(kind, sha).build()).put(body).header("Expect", "100-continue")
            .tag(SendGate::class.java, ownGate).build()
        val (code, _) = callRetrying(req)
        return if (code == 201) Put.CREATED else Put.EXISTS
    }

    /** PUT the manifest. 409 missing_objects / suspicious_shrink are results, not errors. */
    suspend fun commit(deviceId: String, snapshotId: String, manifest: ByteArray, confirmShrink: Boolean = false): Commit {
        require(BackupFormat.DEVICE_ID.matches(deviceId) && BackupFormat.SNAPSHOT_ID.matches(snapshotId))
        val u = url("sets", deviceId, "snapshots", snapshotId).apply { if (confirmShrink) addQueryParameter("confirm_shrink", "1") }.build()
        val req = Request.Builder().url(u).put(manifest.toRequestBody("application/json".toMediaType())).build()
        return try {
            val (_, obj) = callRetrying(req)
            Commit.Committed(obj.bool("replaced") ?: false, obj.long("usage_bytes") ?: 0)
        } catch (e: BridgeException.Api) {
            when {
                e.httpCode == 409 && e.code == "missing_objects" -> Commit.MissingBlobs(Missing(e.body.strings("missing_objects"), e.body.strings("missing_audio")))
                e.httpCode == 409 && e.code == "suspicious_shrink" ->
                    Commit.SuspiciousShrink(e.body.int("previous_recordings") ?: 0, e.body.int("recordings") ?: 0)
                else -> throw e
            }
        }
    }

    // ---- read

    suspend fun list(): Listing {
        val obj = call(Request.Builder().url(url().build()).get().build())
        val sets = (obj["sets"] as? JsonArray).orEmpty().mapNotNull { s ->
            val o = s as? JsonObject ?: return@mapNotNull null
            SetInfo(
                o.str("device_id").orEmpty(), o.str("device_name").orEmpty(),
                (o["snapshots"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::snapshotInfo) },
            )
        }
        return Listing(sets, obj.long("usage_bytes") ?: 0, obj.long("limit_bytes") ?: 0)
    }

    private fun snapshotInfo(o: JsonObject) = SnapshotInfo(
        o.str("id").orEmpty(), o.str("created_at").orEmpty(), o.int("recordings") ?: 0, o.int("tombstones") ?: 0,
        o.int("audio") ?: 0, o.long("bytes") ?: 0, o.str("app_version").orEmpty(),
    )

    /** The newest snapshot of [deviceId] (id from `X-Kirok-Snapshot-Id`), or null when the set does not exist. */
    suspend fun latest(deviceId: String): Pair<String, ByteArray>? = snapshot(deviceId, "latest")

    suspend fun snapshot(deviceId: String, snapshotId: String): Pair<String, ByteArray>? {
        val req = Request.Builder().url(url("sets", deviceId, "snapshots", snapshotId).build()).get().build()
        return raw(req) { resp ->
            if (resp.code == 404) return@raw null
            val bytes = resp.body!!.byteStream().use { s ->
                java.io.ByteArrayOutputStream().also { BackupFormat.copyCapped(s, it, MAX_MANIFEST) }.toByteArray()
            }
            val id = resp.header("X-Kirok-Snapshot-Id")?.takeIf { BackupFormat.SNAPSHOT_ID.matches(it) } ?: snapshotId
            id to bytes
        }
    }

    /** One object, verified against its hash before it is returned. */
    suspend fun getObject(sha: String, dest: File) {
        require(BackupFormat.isHash(sha))
        val req = Request.Builder().url(url("objects", sha).build()).get().build()
        raw(req) { resp ->
            val tmp = File(dest.parentFile, dest.name + ".part")
            val md = MessageDigest.getInstance("SHA-256")
            resp.body!!.byteStream().use { s -> tmp.outputStream().use { out -> copyDigest(s, out, md, BackupFormat.MAX_UNIT_BYTES) } }
            if (with(BackupFormat) { md.digest().hex() } != sha) { tmp.delete(); throw BridgeException.Protocol("hash_mismatch", ReportCode.HASH_MISMATCH) }
            if (!tmp.renameTo(dest)) { dest.delete(); tmp.renameTo(dest) }
        }
    }

    /**
     * Audio with resume: a `.part` file continues with `Range: bytes=n-` + `If-Range: "<sha>"`. A 200 (the bridge's blob
     * changed or ignores ranges) restarts from zero. The finished file is re-hashed; a mismatch deletes it.
     */
    suspend fun downloadAudio(sha: String, dest: File, cap: Long = MAX_AUDIO) {
        require(BackupFormat.isHash(sha))
        val part = File(dest.parentFile, dest.name + ".part")
        val have = if (part.isFile) part.length() else 0L
        val b = Request.Builder().url(url("audio", sha).build()).get()
        if (have > 0) b.header("Range", "bytes=$have-").header("If-Range", "\"$sha\"")
        try {
            downloadInto(b.build(), sha, part, dest, have, cap)
        } catch (e: BridgeException.Api) {
            // 416: the partial file is already as long as (or longer than) the blob — start over once.
            if (e.httpCode != 416 || have == 0L) throw e
            part.delete()
            downloadInto(Request.Builder().url(url("audio", sha).build()).get().build(), sha, part, dest, 0, cap)
        }
    }

    private suspend fun downloadInto(req: Request, sha: String, part: File, dest: File, have: Long, cap: Long) {
        raw(req) { resp ->
            val append = resp.code == 206 && have > 0
            val md = MessageDigest.getInstance("SHA-256")
            if (append) part.inputStream().use { s -> val buf = ByteArray(64 * 1024); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            java.io.FileOutputStream(part, append).use { out ->
                resp.body!!.byteStream().use { s -> copyDigest(s, out, md, cap - (if (append) have else 0)) }
            }
            if (with(BackupFormat) { md.digest().hex() } != sha) { part.delete(); throw BridgeException.Protocol("hash_mismatch", ReportCode.HASH_MISMATCH) }
            if (!part.renameTo(dest)) { dest.delete(); part.renameTo(dest) }
        }
    }

    suspend fun deleteSet(deviceId: String) {
        call(Request.Builder().url(url("sets", deviceId).build()).delete().build())
    }

    // ---- transport

    private fun copyDigest(input: InputStream, out: java.io.OutputStream, md: MessageDigest, cap: Long) {
        val buf = ByteArray(64 * 1024); var total = 0L
        while (true) {
            val n = input.read(buf); if (n < 0) break
            total += n
            if (total > cap) throw BridgeException.Protocol("too_large", ReportCode.TOO_LARGE)
            md.update(buf, 0, n); out.write(buf, 0, n)
        }
    }

    private suspend fun call(req: Request): JsonObject = callRetrying(req).second

    /** Retries `429 busy` after `Retry-After` (default 5 s). */
    internal suspend fun callRetrying(req: Request): Pair<Int, JsonObject> {
        var attempt = 0
        while (true) {
            try {
                return raw(req) { resp -> resp.code to parse(resp) }
            } catch (e: BridgeException.Api) {
                if (e.httpCode != 429 || attempt >= maxBusyRetries) throw e
                attempt++
                sleep((e.retryAfterSec ?: 5L).coerceIn(1, 60) * 1000)
            }
        }
    }

    private fun parse(resp: Response): JsonObject {
        val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
    }

    private suspend fun <T> raw(req: Request, ok: (Response) -> T): T {
        val authed = req.newBuilder().header("Authorization", "Bearer ${token.orEmpty().trim()}").build()
        val response = try {
            sendGate.check(authed)
            http.newCall(authed).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: BridgeException) {
            throw e
        } catch (e: WifiOnlyHoldException) {
            throw BridgeException.WifiOnlyHold()
        } catch (e: IOException) {
            throw BridgeException.Offline(e)
        }
        response.use { resp ->
            if (resp.isSuccessful || resp.code == 404 && req.method == "GET" && req.url.pathSegments.contains("snapshots")) return ok(resp)
            val obj = parse(resp)
            val code = obj.str("error_code")
            // Branch on the bridge's own code first: 403 audio_disabled and 503 backup_disabled are not auth / offline.
            if (code == null) {
                if (resp.code == 401 || resp.code == 403) throw BridgeException.Unauthorized(resp.code)
                if (resp.code in setOf(502, 503, 504)) throw BridgeException.Offline(IOException("HTTP ${resp.code}"))
                if (resp.code == 404 || resp.code == 405) throw BridgeException.Unsupported(resp.code)
            }
            if (code == "unauthorized") throw BridgeException.Unauthorized(resp.code)
            throw BridgeException.Api(resp.code, code ?: "http_${resp.code}", obj.str("error_message"), obj, resp.header("Retry-After")?.trim()?.toLongOrNull())
        }
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.strings(k: String) = (this[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(BackupFormat::isHash) }

    companion object {
        const val MAX_CHECK = 5000
        const val MAX_MANIFEST = 64L * 1024 * 1024
        const val MAX_AUDIO = 2048L * 1024 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()

        /** User-facing text for a backup failure (§6.4). */
        fun messageKo(e: Throwable): String = when (e) {
            is BridgeException.WifiOnlyHold -> "Wi‑Fi 연결을 기다리는 중입니다"
            is BridgeException.NotConfigured -> "PC 브리지가 연결되지 않았습니다"
            is BridgeException.Offline -> "PC 브리지에 연결할 수 없습니다"
            is BridgeException.Unauthorized -> "브리지 인증에 실패했습니다. 페어링을 다시 해 주세요"
            is BridgeException.Unsupported -> "PC 브리지가 백업을 지원하지 않습니다. kirok-bridge를 0.5.0 이상으로 업데이트해 주세요"
            is BridgeException.Api -> when (e.code) {
                "backup_disabled" -> "PC 브리지에서 백업이 꺼져 있습니다"
                "audio_disabled" -> "PC 브리지에서 오디오 백업이 꺼져 있습니다"
                "backup_quota_exceeded" -> "PC 백업 저장 공간이 부족합니다"
                "body_too_large" -> "파일이 PC 백업 크기 제한보다 큽니다"
                "unsupported_format" -> "PC 브리지가 이 백업 형식을 읽지 못합니다. kirok-bridge를 업데이트해 주세요"
                "busy" -> "PC 브리지가 바쁩니다. 잠시 뒤 다시 시도합니다"
                "hash_mismatch", "incomplete_body" -> "전송 중 데이터가 손상되었습니다. 다시 시도합니다"
                else -> "PC 백업 실패 (${e.code})"
            }
            is io.github.stopthinkingman.kirok.data.backup.BackupException -> e.message ?: "백업 실패"
            else -> "백업 실패"
        }
    }
}
