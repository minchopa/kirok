package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.oneShot
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.util.await
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import java.util.UUID
import java.util.concurrent.TimeUnit

class MaiTranscribeClient(
    http: OkHttpClient,
    private val key: String,
    private val provider: MaiProvider = MaiProvider.OPENROUTER,
    private val endpoint: String = "",
    private val preparer: AudioPreparer,
    internal val testBase: String? = null,
    private val modelSpec: ModelSpec = ModelCatalog.BUILTIN_MAI,
    private val gate: SendGate = SendGate.OPEN,
    /** Tests cannot wait that long. */
    readTimeoutMs: Long = 15 * 60_000L,
    writeTimeoutMs: Long = 5 * 60_000L,
) : TranscribeEngine {
    override val id = SttEngineId.MAI_2_5
    override val caps: EngineCaps get() = EngineCaps(modelSpec.diarizeMaxMs, 1000, modelSpec.maxAudioMs, false)
    override val modelWire: String get() = modelSpec.id
    // Every request on a connection of its own. One that the server has closed since the last piece would take the next with
    // it, and that looks like a lost answer: maybe paid for, and at its second time the end of the run.
    private val client = gate.install(http).newBuilder().followRedirects(false).retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS).writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS).build()
    private val azure = provider == MaiProvider.AZURE

    override suspend fun transcribe(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener): Transcript {
        val maxAudioMs = modelSpec.maxAudioMs
        if (maxAudioMs != null && options.durationMs > maxAudioMs) throw EngineException(MAI_TOO_LONG, reportCode = ReportCode.TOO_LONG)
        if (azure && !validAzureEndpoint(endpoint)) throw EngineException("Azure 리소스 엔드포인트를 확인해 주세요.", reportCode = ReportCode.BAD_ENDPOINT)
        return preparer.withAudio(audio) { source ->
            val terms = options.customVocabulary.take(1000)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            val request = Request.Builder()
            val diarize = options.diarize && options.durationMs <= (modelSpec.diarizeMaxMs ?: Long.MAX_VALUE)
            if (azure) {
                // learn.microsoft.com/azure/ai-services/speech-service/mai-transcribe (read 2026-12-23). No "locales": the
                // language is detected, and naming one is meant for when that fails.
                val definition = buildJsonObject {
                    putJsonObject("enhancedMode") {
                        put("enabled", true)
                        put("model", modelSpec.azureModel ?: modelSpec.id)
                        putJsonObject("modelOptions") { put("timestamps", "word") }
                    }
                    if (diarize) putJsonObject("diarization") { put("enabled", true) }
                    if (terms.isNotEmpty()) putJsonObject("phraseList") { putJsonArray("phrases") { terms.forEach { add(it) } } }
                }
                body.addFormDataPart("definition", definition.toString()).addFormDataPart("audio", source.displayName, source.body())
                request.url((testBase ?: endpoint.trimEnd('/')) + "/speechtotext/transcriptions:transcribe?api-version=2025-10-15")
                    .header("Ocp-Apim-Subscription-Key", key)
            } else {
                body.addFormDataPart("model", modelSpec.openRouterId ?: modelSpec.id)
                    .addFormDataPart("response_format", "verbose_json")
                    .addFormDataPart("timestamp_granularities[]", "word")
                if (diarize) body.addFormDataPart("diarize", "true")
                // openrouter.ai/openapi.json (read 2026-12-24): at most 1000 terms of 100 characters.
                terms.filter { it.length <= MAX_KEYTERM }.forEach { body.addFormDataPart("keyterms[]", it) }
                body.addFormDataPart("file", source.displayName, source.body())
                request.url((testBase ?: "https://openrouter.ai") + "/api/v1/audio/transcriptions")
                    .header("Authorization", "Bearer $key")
            }
            // One-shot: a 5xx may already be billed, so OkHttp must not repeat it (503 with Retry-After: 0) either.
            val post = request.post(body.build().oneShot()).build()
            gate.check(post)
            val wire = Wire()
            val call = client.newBuilder().eventListener(wire).build().newCall(post)
            listener.onSubmitting()
            listener.onInteractionCreated("mai:" + UUID.randomUUID())
            try {
                call.await().use {
                    val code = it.code
                    if (!it.isSuccessful) {
                        val said = try { it.peekBody(MAX_ERROR_BYTES).string() } catch (_: java.io.IOException) { null }
                        // Turned down (4xx but 408): not billed. Only 429 is tried again on its own.
                        // Everything else (408, 5xx, OpenRouter's 502 and 504 included) may already have been billed: the
                        // charge stays (Billing.UNKNOWN), and whether it goes out again is for [AutoSend] to say.
                        throw EngineException(MaiErrors.message(code, said, key), code == 429,
                            MaiErrors.billing(code), code, reportCode = ReportCodes.mai(code, azure, MaiErrors.badAudio(code, said)))
                    }
                    val answer = it.body!!.string() // broken off here: a lost response
                    try {
                        parseStt(Json.parseToJsonElement(answer).jsonObject, id, azure, modelSpec.id, options.mayBeEmpty)
                    } catch (e: Exception) {
                        // It did arrive and was paid for, so it is neither lost nor worth sending again unasked ([AutoSend]).
                        throw EngineException(MaiErrors.badResponse(answer, key), billing = Billing.UNKNOWN, code = code, cause = e, reportCode = ReportCode.BAD_RESPONSE)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: EngineException) { throw e }
            catch (e: WifiOnlyHoldException) { throw e } // refused at the wire: not sent, not billed
            catch (e: Exception) {
                // No name, no connection, no handshake, or too late for one of them: whatever it is called, nothing has left.
                if (wire.untouched) throw EngineException("MAI 서버에 연결할 수 없습니다.", true, cause = e, reportCode = ReportCode.OFFLINE)
                lost(e)
            }
        }
    }

    /** How far one call has come. The kind of an exception does not tell: a timeout may be of the connection or of the answer. */
    private class Wire : EventListener() {
        @Volatile private var begun = false
        @Volatile private var leaving = false
        /** Known for certain: the call began, and not even its headers were about to be written. */
        val untouched get() = begun && !leaving
        override fun callStart(call: Call) { begun = true }
        override fun requestHeadersStart(call: Call) { leaving = true }
    }

    private fun lost(e: Exception? = null): Nothing =
        throw EngineException(MaiErrors.LOST, billing = Billing.UNKNOWN, cause = e, reportCode = ReportCode.LOST_RESPONSE)
    override suspend fun resume(jobRef: String, remoteRef: String?, listener: TranscribeListener, audio: AudioSource?): Transcript = lost()
    override suspend fun deleteRemote(remoteRef: String) = Unit

    private companion object { 
        const val MAX_ERROR_BYTES = 64L * 1024
        const val MAX_KEYTERM = 100
    }
}
