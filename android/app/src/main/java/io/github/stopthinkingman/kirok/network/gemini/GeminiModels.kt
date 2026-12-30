package io.github.stopthinkingman.kirok.network.gemini

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ReportCode
import java.io.InputStream

const val TRANSCRIBE_MODEL = "gemini-transcribe-1"
const val DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/"

/** Speaker diarization is only supported for audio up to 15 minutes. */
const val DIARIZATION_MAX_MS = 15L * 60 * 1000
const val MAX_CUSTOM_VOCABULARY = 1000

class AudioSource(
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val open: () -> InputStream,
) {
    /** Local content/file URI for on-device decoding; null for remote-only sources. */
    var uri: String? = null
        private set

    constructor(
        displayName: String,
        mimeType: String,
        sizeBytes: Long,
        open: () -> InputStream,
        uri: String?,
    ) : this(displayName, mimeType, sizeBytes, open) {
        this.uri = uri
    }

    companion object {
        /**
         * The real length of an original. The size a provider or MediaStore reports can be 0 or stale, and size limits
         * and length headers must not rest on that. [stat] = the open file's own length (0 or less when unknown);
         * without one the stream is read once. Unreadable: [declared], and the upload itself reports why.
         */
        fun lengthOf(declared: Long, stat: () -> Long, open: () -> InputStream): Long =
            runCatching(stat).getOrDefault(0L).takeIf { it > 0 } ?: runCatching { count(open) }.getOrDefault(declared)

        fun count(open: () -> InputStream): Long = open().use { input ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) return@use total
                total += n
            }
            total
        }
    }
}

data class RemoteFile(val name: String, val uri: String?, val mimeType: String?, val state: String?)

data class TranscriptionOptions(
    val durationMs: Long,
    val customVocabulary: List<String> = emptyList(),
    val languageCodes: List<String> = listOf("ko-KR"),
    val diarizeMaxMs: Long? = DIARIZATION_MAX_MS,
    /** One piece of a recording: it may hold nothing to transcribe. */
    val mayBeEmpty: Boolean = false,
) {
    val diarize: Boolean get() = durationMs > 0 && (diarizeMaxMs == null || durationMs <= diarizeMaxMs)
}

/** Persistence hooks so a crash/reboot can resume without re-uploading (or re-billing). */
interface TranscribeListener {
    suspend fun onSubmitting() {}
    /** Stopped after [onSubmitting] with nothing on its way: every request was answered with a refusal. */
    suspend fun onNotSubmitted() {}
    suspend fun onFileUploaded(remoteFileName: String) {}
    suspend fun onInteractionCreated(interactionId: String) {}
    /** The server has the request and works on it under this name. */
    suspend fun onAccepted(job: String) {}
    suspend fun onRemoteFileDeleted(remoteFileName: String) {}
}

sealed class GeminiException(message: String, val retryable: Boolean, cause: Throwable? = null) :
    Exception(message, cause) {
    class Auth(message: String, val code: Int? = null) : GeminiException(message, retryable = false)
    class Http(val code: Int, message: String, val reportCode: ReportCode = ReportCodes.http(code)) : GeminiException(message, retryable = code == 408 || code == 429 || code >= 500)
    class InteractionFailed(message: String) : GeminiException(message, retryable = false)
    class FileProcessingFailed(message: String, val reportCode: ReportCode = ReportCode.FILE_FAILED) : GeminiException(message, retryable = false)
    class Timeout(message: String) : GeminiException(message, retryable = true)
    /** The interaction did not finish within the poll budget: terminal for this run, remote input is deleted. */
    class PollTimeout(message: String) : GeminiException(message, retryable = false)
    /** [sent]: false when it is certain that the request never left. */
    class Network(cause: Throwable, val sent: Boolean = true) : GeminiException("네트워크 오류: ${cause.message}", retryable = true, cause)
    class Protocol(message: String) : GeminiException(message, retryable = false)

    /** Gemini no longer has the stored interaction (expired, or the key belongs to another project now). */
    class InteractionGone(code: Int) : GeminiException("interaction not found ($code)", retryable = false)

    /** Resuming the stored interaction can never succeed: a retry has to submit the audio again. */
    val interactionGone: Boolean get() = this is InteractionFailed || this is InteractionGone

    /**
     * Answer to a Files API request: this key cannot reach the file (any more). An expired file (48 h) and one of
     * another project answer 403 as well as 404. 401, 429, 5xx, a lost connection and a missing key say nothing about
     * the file. Only for files: a 403 for an interaction must not lead to a second, billed submission.
     */
    val fileGone: Boolean get() = this is Http && code == 404 || this is Auth && code == 403

    /** The server's words, shown and stored: without what may be a key ([io.github.stopthinkingman.kirok.network.stt.MaiErrors.clean]). */
    private val said: String get() = io.github.stopthinkingman.kirok.network.stt.MaiErrors.clean(message.orEmpty(), "")

    /** Korean user-facing explanation. */
    val messageKo: String
        get() = when (this) {
            is Auth -> "Gemini API 키가 올바르지 않거나 권한이 없습니다. 설정에서 키를 확인해 주세요."
            is InteractionGone -> "Gemini에 이전 전사 작업이 남아 있지 않습니다. '다시 시도'를 누르면 오디오를 다시 보내며 비용이 다시 발생할 수 있습니다."
            is Http -> when {
                code == 429 -> "Gemini API 사용 한도에 걸렸습니다. 잠시 후 자동으로 다시 시도합니다."
                code >= 500 -> "Gemini 서버 오류($code). 잠시 후 자동으로 다시 시도합니다."
                reportCode == ReportCode.AUTH -> Auth("").messageKo
                reportCode == ReportCode.PAYMENT || reportCode == ReportCode.PRECONDITION ->
                    "Gemini API를 쓸 수 없는 상태입니다. Google AI Studio에서 결제 설정과 사용 가능 지역을 확인해 주세요."
                code == 400 -> "오디오 파일을 처리할 수 없습니다(손상 또는 미지원 형식)."
                else -> "Gemini API 오류($code): $said"
            }
            is InteractionFailed -> "전사 실패: $said"
            is FileProcessingFailed -> "오디오 파일 처리 실패: $said"
            is Timeout -> "전사가 오래 걸리고 있습니다. 자동으로 이어서 확인합니다."
            is PollTimeout -> "전사가 제한 시간 안에 끝나지 않았습니다. '다시 시도'로 결과를 다시 확인할 수 있습니다."
            is Network -> "네트워크 연결이 없어 대기 중입니다."
            is Protocol -> "Gemini 응답 형식 오류: $message"
        }
}

object VocabularyMerger {
    private val PHONE = Regex("^[+0-9()\\-\\s]+$")

    /** Call counterpart first, then user vocabulary; de-duplicated and capped at [max]. */
    fun merge(counterpart: String?, userVocabulary: List<String>, max: Int = MAX_CUSTOM_VOCABULARY): List<String> {
        val seen = LinkedHashSet<String>()
        counterpart?.trim()?.takeIf { it.isNotEmpty() && !PHONE.matches(it) }?.let { seen += it }
        for (w in userVocabulary) {
            if (seen.size >= max) break
            w.trim().takeIf { it.isNotEmpty() }?.let { seen += it }
        }
        return seen.take(max)
    }
}
