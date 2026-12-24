package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.*
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.oneShot
import io.github.stopthinkingman.kirok.util.await
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class MaiTranscribeClient(
    http: OkHttpClient,
    private val key: String,
    private val provider: MaiProvider = MaiProvider.OPENROUTER,
    private val endpoint: String = "",
    private val preparer: AudioPreparer,
    internal val testBase: String? = null,
    private val modelSpec: ModelSpec = ModelCatalog.BUILTIN_MAI,
    private val gate: SendGate = SendGate.OPEN,
) : TranscribeEngine {
    override val id = SttEngineId.MAI_2_5
    override val caps: EngineCaps get() = EngineCaps(modelSpec.diarizeMaxMs, 1000, modelSpec.maxAudioMs, false)
    override val modelWire: String get() = modelSpec.id
    private val client = gate.install(http).newBuilder().followRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(15, TimeUnit.MINUTES).writeTimeout(5, TimeUnit.MINUTES).build()
    private val azure = provider == MaiProvider.AZURE

    override suspend fun transcribe(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener): Transcript {
        val maxAudioMs = modelSpec.maxAudioMs
        if (maxAudioMs != null && options.durationMs > maxAudioMs) throw EngineException(MAI_TOO_LONG)
        if (azure && !validAzureEndpoint(endpoint)) throw EngineException("Azure 리소스 엔드포인트를 확인해 주세요.")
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
            val call = client.newCall(post)
            listener.onSubmitting()
            listener.onInteractionCreated("mai:" + UUID.randomUUID())
            try {
                call.await().use {
                    val code = it.code
                    if (!it.isSuccessful) {
                        val said = try { it.peekBody(MAX_ERROR_BYTES).string() } catch (_: java.io.IOException) { null }
                        // Turned down (4xx but 408): not billed. Only 429 is tried again on its own.
                        // Everything else (408, 5xx, OpenRouter's 502 and 504 included) may already have been billed: the
                        // confirmed charge stays (Billing.UNKNOWN) for manual review instead of refunding and retrying.
                        throw EngineException(MaiErrors.message(code, said, key, options.speakerHint.takeIf { diarize }), code == 429,
                            MaiErrors.billing(code))
                    }
                    val answer = it.body!!.string() // broken off here: a lost response
                    try {
                        parseStt(Json.parseToJsonElement(answer).jsonObject, id, azure, modelSpec.id)
                    } catch (_: Exception) {
                        // It did arrive and was paid for, so it is neither lost nor worth sending again unasked.
                        throw EngineException(MaiErrors.badResponse(answer, key), billing = Billing.UNKNOWN)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: EngineException) { throw e }
            catch (e: WifiOnlyHoldException) { throw e } // refused at the wire: not sent, not billed
            catch (e: Exception) {
                if (e is UnknownHostException || e is ConnectException || e is SSLHandshakeException)
                    throw EngineException("MAI 서버에 연결할 수 없습니다.", true)
                lost()
            }
        }
    }

    private fun lost(): Nothing = throw EngineException(TranscribeQueue.LOST_RESPONSE, billing = Billing.UNKNOWN)
    override suspend fun resume(jobRef: String, remoteRef: String?, listener: TranscribeListener, audio: AudioSource?): Transcript = lost()
    override suspend fun deleteRemote(remoteRef: String) = Unit

    private companion object { 
        const val MAX_ERROR_BYTES = 64L * 1024
        const val MAX_KEYTERM = 100
    }
}
