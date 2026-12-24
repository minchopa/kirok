package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.gemini.*

const val MAI_MAX_MS = 7_200_000L
const val MAI_TOO_LONG = "MAI 2.5는 2시간 이하 녹음에 적합합니다. 긴 녹음은 Gemini를 선택해 주세요"
const val LOCAL_DISABLED = "PC의 로컬 전사가 꺼져 있어요. PC를 켜거나 설정에서 다른 엔진을 고르세요."

data class EngineCaps(val diarizeMaxMs: Long?, val maxVocabulary: Int, val maxAudioMs: Long?, val resumable: Boolean)

enum class SttEngineId(val key: String, val wire: String, val microsPerMinute: Long, val caps: EngineCaps) {
    // Conservative preview rate when no key is configured. Never submitted directly.
    AUTO("auto", "auto", 3200, EngineCaps(MAI_MAX_MS, 1000, null, false)),
    GEMINI("gemini", TRANSCRIBE_MODEL, 3200, EngineCaps(DIARIZATION_MAX_MS, 1000, null, true)),
    MAI_2_5("mai", "mai-transcribe-2.5", 1667, EngineCaps(MAI_MAX_MS, 1000, MAI_MAX_MS, false)),
    LOCAL_COHERE("local", "cohere-transcribe-2.0-nano", 0, EngineCaps(null, 0, null, true)),
    ON_DEVICE("ondevice", "ondevice", 0, EngineCaps(null, 0, null, true))
}

enum class MaiProvider { OPENROUTER, AZURE }

/**
 * The key goes to this host: https, one resource name, and nothing after Microsoft's own domain. The Speech documents show
 * cognitiveservices.azure.com only; whether a Foundry host (services.ai.azure.com) transcribes is not written there.
 */
fun validAzureEndpoint(value: String) =
    Regex("https://[a-zA-Z0-9][a-zA-Z0-9-]{0,62}\\.(?:cognitiveservices|services\\.ai)\\.azure\\.com/?").matches(value)

/** How long a recording may be for MAI to be asked for its speakers. */
object MaiSpeakers {
    /**
     * Not an official number. Microsoft says that recordings with speakers must be shorter without saying how short;
     * this is the shortest length at which users reported failures (408, 500, 503), others saw them from 32 minutes on.
     */
    const val PHONE_READY_MAX_MS = 15 * 60_000L

    /** The switch as the settings call it. */
    const val PHONE_SWITCH = "화자가 없는 녹음은 이 기기에서 화자 분리"

    /** Can this phone separate one recording: the switch, both models, and whether its length passes the check before a run. */
    data class Phone(val on: Boolean, val model: Boolean, val fits: Boolean) {
        val ready get() = on && model && fits
    }

    /** Shorter only when this phone can separate the recording instead: no one loses speakers they had. */
    fun maxMs(modelMax: Long?, phone: Phone): Long? =
        if (phone.ready) minOf(modelMax ?: Long.MAX_VALUE, PHONE_READY_MAX_MS) else modelMax

    /** Only when following it makes the next request a different one: without speakers, which this phone then finds. */
    fun hint(durationMs: Long, phone: Phone): String? {
        if (durationMs <= PHONE_READY_MAX_MS || !phone.fits || phone.ready) return null
        val what = when {
            phone.on -> "기기 내 화자 분리 모델을 받은 뒤"
            phone.model -> "설정의 \"$PHONE_SWITCH\"를 켠 뒤"
            else -> "기기 내 화자 분리 모델을 받고 설정의 \"$PHONE_SWITCH\"를 켠 뒤"
        }
        return "$what 다시 시도하면 해결될 수 있습니다."
    }
}

object EngineRef {
    fun engineOf(ref: String) = when {
        ref.startsWith("mai:") -> SttEngineId.MAI_2_5
        ref.startsWith("br:") -> SttEngineId.LOCAL_COHERE
        ref.startsWith("dev:") -> SttEngineId.ON_DEVICE
        else -> SttEngineId.GEMINI
    }
}

enum class Billing { NOT_BILLED, UNKNOWN }
open class EngineException(val messageKo: String, val retryable: Boolean = false, val billing: Billing = Billing.NOT_BILLED) :
    Exception(messageKo)

/** On-device: recognition is done and checkpointed; diarization of this long recording waits for charging. */
class WaitForChargeException : EngineException("충전기를 연결하면 화자를 나눕니다", retryable = true)

interface TranscribeEngine {
    val id: SttEngineId
    val caps get() = id.caps
    val modelWire: String get() = id.wire
    fun notReadyReason(s: AppSettings) = s.notReadyReason(id)
    suspend fun transcribe(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener): Transcript
    suspend fun resume(jobRef: String, remoteRef: String?, listener: TranscribeListener, audio: AudioSource? = null): Transcript
    suspend fun deleteRemote(remoteRef: String)
}

private val audioExtensions = setOf("m4a", "mp4", "mp3", "wav", "ogg", "opus", "flac", "aac", "amr", "3gp", "webm", "mka", "wma", "aiff")

internal fun uploadName(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return if (ext in audioExtensions) "audio.$ext" else "audio"
}

internal fun AudioSource.anonymous() = AudioSource(uploadName(displayName), mimeType, sizeBytes, open)

class GeminiEngineAdapter(
    private val client: GeminiTranscribeClient,
    override val caps: EngineCaps = SttEngineId.GEMINI.caps,
    override val modelWire: String = TRANSCRIBE_MODEL,
) : TranscribeEngine {
    override val id = SttEngineId.GEMINI
    override suspend fun transcribe(audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener) =
        client.transcribe(audio.anonymous(), options, listener)
    /** [transcribe] with a file already on Gemini ([uploaded]); it is uploaded again only when it is gone. */
    suspend fun continueWith(uploaded: String, audio: AudioSource, options: TranscriptionOptions, listener: TranscribeListener) =
        client.transcribe(audio.anonymous(), options, listener, uploaded)
    override suspend fun resume(jobRef: String, remoteRef: String?, listener: TranscribeListener, audio: AudioSource?) =
        client.resume(jobRef, remoteRef, listener)
    override suspend fun deleteRemote(remoteRef: String) = client.deleteFile(remoteRef)
}
