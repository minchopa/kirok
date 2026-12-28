package io.github.stopthinkingman.kirok.network.bridge

import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

/** v2: typed results may carry `mindmap`, `interview_details`, `brief_details` (cache keys must not collide with v1). */
const val PROMPT_VERSION = "v2"

object IdempotencyKey {
    /** `sha256(audio) + promptVersion(+template) + provider`, as one opaque key. */
    fun of(audioSha256: String, promptVersion: String, template: String, provider: String): String =
        "$audioSha256:$promptVersion-$template:$provider"
}

/** Client for the user's own PC subscription-AI bridge (reached over Tailscale HTTPS). */
class BridgeClient(
    http: OkHttpClient,
    private val baseUrl: String?,
    private val token: String?,
    private val initialPollMs: Long = 2_000,
    private val maxPollMs: Long = 30_000,
    /** Stay under WorkManager's 10-minute execution limit; the job keeps running on the PC and is re-polled. */
    private val maxWaitMs: Long = 8 * 60 * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * v3.1 W2: asked right before every POST that carries content (Ask, summary submit, polish submit), with the
     * latest settings and network. false → [BridgeException.WifiOnlyHold], nothing sent. Health and polling GETs are not
     * gated (no recording content leaves the phone).
     */
    private val sendAllowed: suspend () -> Boolean = { true },
) {
    /** Also asked at the wire, for requests OkHttp repeats by itself. */
    private val http: OkHttpClient = SendGate(sendAllowed).install(http)

    private suspend fun gateSend() { if (!sendAllowed()) throw BridgeException.WifiOnlyHold() }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false; encodeDefaults = true }

    val isConfigured: Boolean get() = !baseUrl.isNullOrBlank() && !token.isNullOrBlank() && base() != null

    private fun base(): HttpUrl? = baseUrl?.trim()?.trimEnd('/')?.plus("/")?.toHttpUrlOrNull()

    private fun requireBase(): HttpUrl {
        if (!isConfigured) throw BridgeException.NotConfigured()
        return base()!!
    }

    suspend fun health(): BridgeHealth {
        val url = requireBase().newBuilder().addPathSegments("v1/health").build()
        val obj = execute(Request.Builder().url(url).get().build())
        fun provider(name: String?, o: JsonObject?): ProviderStatus? {
            val n = name ?: o?.str("name") ?: return null
            return ProviderStatus(
                name = n,
                installed = o?.bool("installed") ?: false,
                enabled = o?.bool("enabled") ?: true,
                loggedIn = o?.bool("logged_in"),
                version = o?.str("version"),
                message = o?.str("last_error") ?: o?.str("error") ?: o?.str("message"),
                lastOkAt = o?.str("last_ok_at"),
                lastError = o?.str("last_error") ?: o?.str("error"),
            )
        }
        val providers = when (val p = obj["providers"]) {
            is JsonArray -> p.mapNotNull { provider(null, it as? JsonObject) }
            is JsonObject -> p.mapNotNull { (name, v) -> provider(name, v as? JsonObject) }
            else -> emptyList()
        }
        val ok = obj.bool("ok") ?: (obj.str("status")?.lowercase() in setOf("ok", "healthy"))
        return BridgeHealth(
            ok = ok, version = obj.str("version"), providers = providers, fallbackOrder = obj.order(),
            capabilities = parseCapabilities(obj["capabilities"]),
        )
    }

    private fun JsonObject.order(): List<String> =
        (this["fallback_order"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    /** Saves the order the bridge tries its CLIs in and returns the saved one (`PUT /v1/providers/order`, 0.7.2). */
    suspend fun setProviderOrder(order: List<String>): List<String> {
        val url = requireBase().newBuilder().addPathSegments("v1/providers/order").build()
        val body = JsonObject(mapOf("fallback_order" to JsonArray(order.map(::JsonPrimitive))))
        gateSend()
        val saved = execute(Request.Builder().url(url).put(body.toString().toRequestBody(JSON)).build()).order()
        return saved.ifEmpty { throw BridgeException.Protocol("브리지 응답에 순서가 없습니다") }
    }

    private fun JsonObject.level(): Int =
        (this["level"] as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toIntOrNull()?.takeIf { it in 1..3 }
            ?: throw BridgeException.Protocol("브리지 응답에 단계가 없습니다")

    /** How much the automation tool on the PC may start by itself, 1 to 3 (`/v1/automation/level`, 0.7.4). */
    suspend fun automationLevel(): Int =
        execute(Request.Builder().url(requireBase().newBuilder().addPathSegments("v1/automation/level").build()).get().build()).level()

    /** Saves the level on the PC and returns the saved one. */
    suspend fun setAutomationLevel(level: Int): Int {
        val url = requireBase().newBuilder().addPathSegments("v1/automation/level").build()
        val body = JsonObject(mapOf("level" to JsonPrimitive(level)))
        gateSend()
        return execute(Request.Builder().url(url).put(body.toString().toRequestBody(JSON)).build()).level()
    }

    /**
     * Synchronous Ask AI call (`POST /v1/ask`). Use a client whose read timeout exceeds the bridge's 75 s cap.
     * Old bridges answer 404/405 (plain-text ServeMux) → [BridgeException.Unsupported].
     */
    suspend fun ask(request: AskRequest): AskResponse {
        val url = requireBase().newBuilder().addPathSegments("v1/ask").build()
        val body = json.encodeToString(AskRequest.serializer(), request).toRequestBody(JSON)
        gateSend()
        val obj = try {
            execute(Request.Builder().url(url).post(body).build())
        } catch (e: BridgeException.Api) {
            if (e.code == "http_404" || e.code == "http_405") throw BridgeException.Unsupported(e.httpCode)
            throw e
        }
        val answer = obj.str("answer")?.takeIf { it.isNotBlank() } ?: throw BridgeException.Protocol("답변(answer)이 비어 있습니다")
        val citations = (obj["citations"] as? JsonArray).orEmpty().mapNotNull { c ->
            val o = c as? JsonObject ?: return@mapNotNull null
            val quote = o.str("quote").orEmpty().trim()
            val t = o.str("t").orEmpty().trim()
            if (quote.isEmpty() && t.isEmpty()) null
            else AskCitation(t, quote, o.str("ref")?.takeIf { it.isNotBlank() }, (o["u"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.takeIf { it >= 0 && it % 1.0 == 0.0 }?.toInt())
        }
        val followUps = (obj["follow_ups"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        return AskResponse(
            answer = answer.trim(),
            citations = citations,
            followUps = followUps,
            providerUsed = obj.str("provider_used"),
            elapsedMs = (obj["elapsed_ms"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
        )
    }

    /** Re-deliver an existing summary to the PC automatic-save sinks (`POST /v1/sinks/deliver`). */
    suspend fun deliverToSinks(request: SummaryRequest, result: JsonElement) {
        val base = json.encodeToJsonElement(SummaryRequest.serializer(), request).jsonObject
        val bodyObj = JsonObject(base + ("result" to result))
        val url = requireBase().newBuilder().addPathSegments("v1/sinks/deliver").build()
        gateSend()
        execute(Request.Builder().url(url).post(bodyObj.toString().toRequestBody(JSON)).build())
    }

    suspend fun submit(request: SummaryRequest): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/summaries").build()
        val body = json.encodeToString(SummaryRequest.serializer(), request).toRequestBody(JSON)
        val req = Request.Builder().url(url)
            .header("Idempotency-Key", request.idempotencyKey)
            .post(body).build()
        gateSend()
        return decodeJob(execute(req))
    }

    suspend fun get(id: String): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/summaries").addPathSegment(id).build()
        return decodeJob(execute(Request.Builder().url(url).get().build()))
    }

    /** Submit (idempotent) then poll with exponential backoff until done/failed. Returns the summary JSON. */
    suspend fun summarize(request: SummaryRequest, onSubmitted: suspend (String) -> Unit = {}): JsonElement {
        val job = submit(request)
        onSubmitted(job.id)
        return try {
            awaitJob(job)
        } catch (e: BridgeException.Api) {
            // Bridge restarted (in-memory jobs lost): resubmit once with the same idempotency key.
            if (e.code != "not_found") throw e
            val again = submit(request)
            onSubmitted(again.id)
            awaitJob(again)
        }
    }

    // ---- v0.3 polish (§8.4): same submit/poll shape as summaries.
    suspend fun submitPolish(request: PolishRequest): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/polish").build()
        val body = json.encodeToString(PolishRequest.serializer(), request).toRequestBody(JSON)
        gateSend()
        val obj = try {
            execute(Request.Builder().url(url).header("Idempotency-Key", request.idempotencyKey).post(body).build())
        } catch (e: BridgeException.Api) {
            if (e.code == "http_404" || e.code == "http_405") throw BridgeException.Unsupported(e.httpCode)
            throw e
        }
        return decodeJob(obj)
    }

    suspend fun getPolish(id: String): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/polish").addPathSegment(id).build()
        return decodeJob(execute(Request.Builder().url(url).get().build()))
    }

    /** Submit + poll one polish batch; returns the `utterances` of the result (validated again by the caller). */
    suspend fun polish(request: PolishRequest, onSubmitted: suspend (String) -> Unit = {}): List<PolishUtteranceWire> {
        var job = submitPolish(request)
        onSubmitted(job.id)
        val result = try {
            awaitJob(job, ::getPolish)
        } catch (e: BridgeException.Api) {
            if (e.code != "not_found") throw e
            job = submitPolish(request)
            awaitJob(job, ::getPolish)
        }
        val arr = (result as? JsonObject)?.get("utterances") as? JsonArray ?: throw BridgeException.Protocol("정리 결과(utterances)가 없습니다")
        return arr.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val u = (o["u"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return@mapNotNull null
            PolishUtteranceWire(u, o.str("text").orEmpty())
        }
    }

    // ---- bridge 0.7.0 AI 보정(추측): same submit/poll shape as polish.
    suspend fun submitCorrect(request: CorrectRequest): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/correct").build()
        val body = json.encodeToString(CorrectRequest.serializer(), request).toRequestBody(JSON)
        gateSend()
        val obj = try {
            execute(Request.Builder().url(url).header("Idempotency-Key", request.idempotencyKey).post(body).build())
        } catch (e: BridgeException.Api) {
            if (e.code == "http_404" || e.code == "http_405") throw BridgeException.Unsupported(e.httpCode)
            throw e
        }
        return decodeJob(obj)
    }

    suspend fun getCorrect(id: String): SummaryJob {
        val url = requireBase().newBuilder().addPathSegments("v1/correct").addPathSegment(id).build()
        return decodeJob(execute(Request.Builder().url(url).get().build()))
    }

    /** Submit + poll one correct batch; returns the raw `result` (validated again by CorrectRules). */
    suspend fun correct(request: CorrectRequest): JsonElement {
        var job = submitCorrect(request)
        return try {
            awaitJob(job, ::getCorrect)
        } catch (e: BridgeException.Api) {
            if (e.code != "not_found") throw e
            job = submitCorrect(request)
            awaitJob(job, ::getCorrect)
        }
    }

    suspend fun awaitJob(initial: SummaryJob, fetch: suspend (String) -> SummaryJob = ::get): JsonElement {
        var job = initial
        var wait = initialPollMs
        val deadline = clock() + maxWaitMs
        while (true) {
            if (job.isDone) return job.result ?: throw BridgeException.Protocol("요약 결과(result)가 비어 있습니다")
            if (job.isFailed) {
                val err = job.error ?: BridgeError("unknown")
                throw BridgeException.Api(200, err.code, err.message)
            }
            if (clock() > deadline) throw BridgeException.Api(200, "timeout", "요약 대기 시간 초과")
            delay(wait)
            wait = minOf(wait * 2, maxPollMs)
            job = fetch(job.id)
        }
    }

    private fun decodeJob(obj: JsonObject): SummaryJob {
        val id = obj.str("job_id") ?: obj.str("id") ?: throw BridgeException.Protocol("브리지 응답에 job_id가 없습니다")
        val nested = obj["error"] as? JsonObject
        val code = obj.str("error_code")?.takeIf { it.isNotBlank() } ?: nested?.str("code") ?: obj.str("error")
        val message = obj.str("error_message")?.takeIf { it.isNotBlank() } ?: nested?.str("message")
        return SummaryJob(
            id = id,
            status = obj.str("status") ?: "queued",
            provider = obj.str("provider_used") ?: obj.str("provider"),
            result = obj["result"]?.takeIf { it !is JsonNull },
            error = code?.let { BridgeError(it, message) },
        )
    }

    private suspend fun execute(request: Request): JsonObject {
        val authed = request.newBuilder().header("Authorization", "Bearer ${token.orEmpty().trim()}").build()
        val response: Response = try {
            http.newCall(authed).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: WifiOnlyHoldException) {
            throw BridgeException.WifiOnlyHold()
        } catch (e: IOException) {
            throw BridgeException.Offline(e)
        }
        response.use { resp ->
            val read = runCatching { resp.body?.string() }
            val text = read.getOrNull().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!resp.isSuccessful) {
                val nested = obj?.get("error") as? JsonObject
                val code = obj?.str("error_code") ?: nested?.str("code") ?: obj?.str("code") ?: obj?.str("error")
                val message = obj?.str("error_message") ?: nested?.str("message") ?: obj?.str("message")
                // Bearer token rejected (the bridge's own error code is "unauthorized").
                if ((resp.code == 401 || resp.code == 403) && code != BridgeErrorCodes.AUTH_EXPIRED) {
                    throw BridgeException.Unauthorized(resp.code)
                }
                // Reverse proxy (tailscale serve) up but the bridge process is down.
                if (code == null && resp.code in setOf(502, 503, 504)) throw BridgeException.Offline(IOException("HTTP ${resp.code}"))
                val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                throw BridgeException.Api(resp.code, code ?: "http_${resp.code}", message, retryAfterSec = retryAfter)
            }
            return obj ?: throw BridgeException.Protocol("브리지 응답이 JSON 객체가 아닙니다", cause = read.exceptionOrNull())
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        const val PAIRING_TYPE = "kirok-bridge"
        const val PAIRING_VERSION = 1

        /** Parse a pairing QR / pasted JSON: {"url":"https://...","token":"..."} (aliases accepted). */
        fun parsePairing(raw: String): BridgePairing? {
            val obj = runCatching { Json.parseToJsonElement(raw.trim()).jsonObject }.getOrNull() ?: return null
            // Optional envelope fields emitted by the bridge (`{"v":1,"type":"kirok-bridge",...}`):
            // when present (even as null/object) they must match exactly, otherwise the payload is rejected.
            if (obj.containsKey("type")) {
                val type = obj["type"] as? JsonPrimitive ?: return null
                if (!type.isString || type.content != PAIRING_TYPE) return null
            }
            if (obj.containsKey("v")) {
                val v = obj["v"] as? JsonPrimitive ?: return null
                if (v.isString || v.content != "1") return null
            }
            fun s(vararg keys: String) = keys.firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { v -> v.isNotEmpty() } }
            val url = s("url", "bridge_url", "base_url", "endpoint") ?: return null
            val token = s("token", "bearer", "bearer_token") ?: return null
            if (!isAllowedUrl(url)) return null
            return BridgePairing(url.trimEnd('/'), token)
        }

        /** Only HTTPS is accepted (Tailscale serve provides certificates); no cleartext. */
        fun isAllowedUrl(url: String): Boolean {
            val u = url.trim().toHttpUrlOrNull() ?: return false
            return u.isHttps
        }

        /** `+mm` marks mind-map requests so a cached result without a mind map is never returned for them. */
        fun idempotencyKey(audioSha256: String, template: String, provider: String, includeMindmap: Boolean = false) =
            IdempotencyKey.of(audioSha256, PROMPT_VERSION, if (includeMindmap) "$template+mm" else template, provider)

        private fun int(e: JsonElement?): Int =
            (e as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toDoubleOrNull()?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt() ?: 0

        /** Missing / malformed → legacy capabilities (v0.1 bridge). */
        fun parseCapabilities(e: JsonElement?): BridgeCapabilities {
            val o = e as? JsonObject ?: return BridgeCapabilities.LEGACY
            val templates = (o["templates"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf(String::isNotEmpty) }
                ?.takeIf { it.isNotEmpty() } ?: BridgeCapabilities.LEGACY_TEMPLATES
            fun flag(k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull ?: false
            return BridgeCapabilities(
                ask = flag("ask"), mindmap = flag("mindmap"), templates = templates,
                customTemplate = flag("custom_template"), notes = flag("notes"), glossary = flag("glossary"),
                evidence = flag("evidence"), summaryLanguage = flag("summary_language"), askMulti = flag("ask_multi"),
                speakerLabels = flag("speaker_labels"), autoInterview = flag("auto_interview"),
                polish = flag("polish"), correct = flag("correct"), transcribe = flag("transcribe"),
                updates = flag("updates"),
                transcribeEngine = ((o["transcribe_engine"] ?: o["transcribe_model"]) as? JsonPrimitive)?.contentOrNull,
                backup = flag("backup"), backupAudio = flag("backup") && flag("backup_audio"),
                backupFormat = int(o["backup_format"]),
                backupObjectMb = int((o["limits"] as? JsonObject)?.get("backup_object_mb")),
                backupAudioMb = int((o["limits"] as? JsonObject)?.get("backup_audio_mb")),
                sinks = (o["sinks"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.orEmpty(),
                providerOrder = flag("provider_order"), events = flag("events"),
                automationLevel = flag("automation_level"),
                library = flag("library"), readable = flag("readable"),
            )
        }
    }
}
