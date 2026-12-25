package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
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
    private val onHealth: suspend (JsonElement?) -> Unit = {},
) : TranscribeEngine {
    override val id = SttEngineId.LOCAL_COHERE
    private val client = gate.install(http).newBuilder().followRedirects(false)
        .readTimeout(30, java.util.concurrent.TimeUnit.MINUTES).build()

    private suspend fun send(path: String, body: RequestBody? = null, delete: Boolean = false): JsonObject {
        val request = Request.Builder().url(base.trimEnd('/') + "/v1/" + path).header("Authorization", "Bearer $token")
        if (delete) request.delete() else if (body != null) request.post(body)
        try {
            gate.check(request.build())
            client.newCall(request.build()).await().use {
                if (delete && (it.isSuccessful || it.code in listOf(404, 405))) return JsonObject(emptyMap())
                val raw = it.body!!.string()
                if (!it.isSuccessful) {
                    if (raw.contains("transcribe_disabled")) throw EngineException(LOCAL_DISABLED, true, code = it.code, reportCode = ReportCode.TRANSCRIBE_DISABLED)
                    if (it.code in listOf(404, 405) && path.startsWith("transcribe/")) throw MissingJob()
                    throw EngineException("PC 브리지 전사 오류 (" + it.code + ")", it.code >= 500 || it.code == 429,
                        code = it.code, reportCode = ReportCodes.pcTranscribe(it.code, raw))
                }
                return Json.parseToJsonElement(raw).jsonObject
            }
        } catch (e: WifiOnlyHoldException) { throw e
        } catch (e: IOException) { throw EngineException(LOCAL_DISABLED, true, cause = e, reportCode = ReportCode.OFFLINE) }
    }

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
        return result(uuid, send("transcribe", body))
    }

    private suspend fun result(uuid: String, first: JsonObject): Transcript {
        var data = first
        repeat(160) {
            when (data.str("status")) {
                "queued", "running" -> { delay(3000); data = send("transcribe/$uuid") }
                "failed" -> throw EngineException("PC 로컬 전사에 실패했습니다. 브리지 설정을 확인해 주세요.",
                    reportCode = ReportCodes.pcJob(data.str("error_code")))
                else -> return parseStt(data, id)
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
