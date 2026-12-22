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
            if (azure) {
                val definition = buildJsonObject {
                    putJsonArray("locales") { add("ko") }
                    putJsonObject("enhancedMode") { put("enabled", true); put("model", modelSpec.azureModel ?: modelSpec.id) }
                    putJsonObject("modelOptions") { put("timestamps", "word") }
                    putJsonObject("diarization") { put("enabled", true) }
                    if (terms.isNotEmpty()) putJsonObject("phraseList") { putJsonArray("phrases") { terms.forEach { add(it) } } }
                }
                body.addFormDataPart("definition", definition.toString()).addFormDataPart("audio", source.displayName, source.body())
                request.url((testBase ?: endpoint.trimEnd('/')) + "/speechtotext/transcriptions:transcribe?api-version=2025-10-15")
                    .header("Ocp-Apim-Subscription-Key", key)
            } else {
                body.addFormDataPart("model", modelSpec.openRouterId ?: modelSpec.id)
                    .addFormDataPart("response_format", "verbose_json")
                    .addFormDataPart("timestamp_granularities[]", "word")
                    .addFormDataPart("diarize", "true")
                terms.forEach { body.addFormDataPart("keyterms[]", it) }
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
                        if (code in listOf(400,401,402,403,404,413,429)) {
                            val message = when (code) {
                                401,403 -> "MAI API 키와 권한을 확인해 주세요."
                                402 -> "OpenRouter 크레딧을 충전해 주세요."
                                413 -> "오디오 파일이 너무 큽니다."
                                else -> "MAI 전사 요청 실패 ($code)"
                            }
                            throw EngineException(message, code == 429)
                        }
                        // 5xx (including OpenRouter 502): the request may already have been billed. Keep the
                        // confirmed charge (Billing.UNKNOWN) for manual review instead of refunding and retrying.
                        lost()
                    }
                    parseStt(Json.parseToJsonElement(it.body!!.string()).jsonObject, id, azure, modelSpec.id)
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
}
