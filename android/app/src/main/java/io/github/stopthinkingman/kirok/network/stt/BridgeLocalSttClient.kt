package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.Wire
import io.github.stopthinkingman.kirok.network.oneShot
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import okhttp3.*
import java.io.IOException
import java.util.UUID

class BridgeLocalSttClient(
    http: OkHttpClient,
    private val base: String,
    private val token: String,
    private val gate: SendGate = SendGate.OPEN,
    /** Tests cannot wait that long. */
    readTimeoutMs: Long = 30 * 60_000L,
    private val onHealth: suspend (JsonElement?) -> Unit = {},
) : TranscribeEngine {
    override val id = SttEngineId.LOCAL_COHERE
    private val client = gate.install(http).newBuilder().followRedirects(false)
        .readTimeout(readTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
    /** For the recording itself: only [AutoSend] says whether it goes out again. */
    private val once = Wire.once(client).build()

    /**
     * [body]: the recording. A failure of that request is [Billing.UNKNOWN] when the PC may have worked on it, which here only
     * means that it counts; it costs nothing.
     */
    private suspend fun send(path: String, body: RequestBody? = null, delete: Boolean = false): JsonObject {
        val request = Request.Builder().url(base.trimEnd('/') + "/v1/" + path).header("Authorization", "Bearer $token")
        if (delete) request.delete() else if (body != null) request.post(body.oneShot())
        val wire = Wire()
        try {
            gate.check(request.build())
            val by = if (body == null) client else once.newBuilder().eventListener(wire).build()
            by.newCall(request.build()).await().use {
                if (delete && (it.isSuccessful || it.code in listOf(404, 405))) return JsonObject(emptyMap())
                val raw = it.body!!.string()
                if (!it.isSuccessful) {
                    if (raw.contains("transcribe_disabled")) throw EngineException(LOCAL_DISABLED, true, code = it.code, reportCode = ReportCode.TRANSCRIBE_DISABLED)
                    if (it.code in listOf(404, 405) && path.startsWith("transcribe/")) throw MissingJob()
                    if (body != null) throw EngineException(
                        when (MaiErrors.billing(it.code)) {
                            Billing.UNKNOWN -> SendWords.PC.unanswered(it.code)
                            else -> if (it.code == 429) "PC가 다른 전사를 하고 있습니다." else SendWords.PC.refused(it.code)
                        }, it.code == 429, MaiErrors.billing(it.code), it.code, reportCode = ReportCodes.pcTranscribe(it.code, raw))
                    throw EngineException("PC 브리지 전사 오류 (" + it.code + ")", it.code >= 500 || it.code == 429,
                        code = it.code, reportCode = ReportCodes.pcTranscribe(it.code, raw))
                }
                return try { Json.parseToJsonElement(raw).jsonObject } catch (e: IllegalArgumentException) {
                    // To a question that costs nothing something else has answered: a proxy, a login page.
                    throw if (body != null) unreadable(e) else EngineException(LOCAL_DISABLED, true, cause = e, reportCode = ReportCode.BAD_RESPONSE)
                }
            }
        } catch (e: WifiOnlyHoldException) { throw e
        } catch (e: IOException) {
            if (body != null && !wire.untouched) throw EngineException(SendWords.PC.lost, billing = Billing.UNKNOWN, cause = e, reportCode = ReportCode.LOST_RESPONSE)
            throw EngineException(LOCAL_DISABLED, true, cause = e, reportCode = ReportCode.OFFLINE)
        }
    }

    private fun unreadable(e: Exception) =
        EngineException(SendWords.PC.unreadable, billing = Billing.UNKNOWN, code = 200, cause = e, reportCode = ReportCode.BAD_RESPONSE)

    class MissingJob : Exception()

    override suspend fun transcribe(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener) =
        submit(UUID.randomUUID().toString(), audio, options, listener)

    suspend fun submit(uuid: String, audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener): Transcript {
        val caps = send("health")["capabilities"]
        onHealth(caps)
        if ((caps as? JsonObject)?.str("transcribe") != "true") throw EngineException(LOCAL_DISABLED, true, reportCode = ReportCode.TRANSCRIBE_DISABLED)
        val meta = buildJsonObject {
            put("idempotency_key", uuid); put("language", "ko"); put("duration_ms", options.durationMs)
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("meta", meta.toString())
            .addFormDataPart("language", "ko")
            .addFormDataPart(if (caps.str("transcribe_engine") != null) "audio" else "file", uploadName(audio.displayName), audio.body()).build()
        listener.onSubmitting()
        listener.onInteractionCreated("br:$uuid")
        val first = send("transcribe", body)
        return try { result(uuid, first, options.mayBeEmpty) } catch (e: EngineException) {
            // The PC has it, so what became of it is not known: it counts as sent.
            throw if (e.billing == Billing.UNKNOWN || !e.retryable) e
                else EngineException(e.messageKo, billing = Billing.UNKNOWN, cause = e, reportCode = e.reportCode)
        } catch (_: MissingJob) {
            throw EngineException(SendWords.PC.lost, billing = Billing.UNKNOWN, reportCode = ReportCode.JOB_MISSING)
        }
    }

    /** What became of an earlier [submit]; null when the PC does not know it (it keeps nothing once it has answered). */
    suspend fun ask(jobRef: String): Transcript? {
        val uuid = jobRef.removePrefix("br:")
        return try { result(uuid, send("transcribe/$uuid"), mayBeEmpty = true) } catch (_: MissingJob) { null }
    }

    private suspend fun result(uuid: String, first: JsonObject, mayBeEmpty: Boolean = false): Transcript {
        var data = first
        repeat(160) {
            when (data.str("status")) {
                "queued", "running" -> { delay(3000); data = send("transcribe/$uuid") }
                "failed" -> throw EngineException("PC 로컬 전사에 실패했습니다. 브리지 설정을 확인해 주세요.", billing = Billing.UNKNOWN, code = 200,
                    reportCode = ReportCodes.pcJob(data.str("error_code")))
                else -> return try { parseStt(data, id, mayBeEmpty = mayBeEmpty) } catch (e: Exception) { throw unreadable(e) }
            }
        }
        throw EngineException("PC에서 전사 중입니다. 잠시 후 다시 확인합니다.", true, reportCode = ReportCode.STILL_RUNNING)
    }

    override suspend fun resume(jobRef: String, remoteRef: String?, listener: TranscribeListener, audio: AudioSource?): Transcript {
        val uuid = jobRef.removePrefix("br:")
        return result(uuid, send("transcribe/$uuid"))
    }

    override suspend fun deleteRemote(remoteRef: String) {
        send("transcribe/" + remoteRef.removePrefix("br:"), delete = true)
    }
}
