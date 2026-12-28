package io.github.stopthinkingman.kirok.network.bridge

import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.data.model.RecordingState

sealed class BridgeException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Bridge URL/token not configured: summaries wait. */
    class NotConfigured : BridgeException("PC 브리지가 연결되지 않았습니다")
    /** PC off, Tailscale disconnected, DNS failure, timeout... */
    class Offline(cause: Throwable?) : BridgeException("PC 브리지에 연결할 수 없습니다", cause)
    /** Bearer token rejected (HTTP 401/403). */
    class Unauthorized(val code: Int) : BridgeException("브리지 인증 실패($code)")
    /** Structured error from the bridge (`auth_expired`, `rate_limited`, `provider_unavailable`, ...). */
    class Api(
        val httpCode: Int,
        val code: String,
        val detail: String?,
        /** The error body (backup 409s carry missing_objects / previous_recordings). */
        val body: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
        val retryAfterSec: Long? = null,
    ) : BridgeException("$code: ${detail.orEmpty()}")
    class Protocol(message: String, val reportCode: ReportCode = ReportCode.BAD_RESPONSE, cause: Throwable? = null) : BridgeException(message, cause)
    /** The bridge is too old for this endpoint (404/405 from a v0.1 ServeMux). */
    class Unsupported(val httpCode: Int) : BridgeException("브리지가 이 기능을 지원하지 않습니다($httpCode)")
    /**
     * v3.1 W2 (review P1): Wi-Fi only is on and the phone is on mobile data at the moment a body (transcript,
     * question, polish batch) would be POSTed. Nothing was sent.
     */
    class WifiOnlyHold : BridgeException("Wi‑Fi 전용 · 모바일 데이터에서는 보내지 않습니다")
}

/** Korean messages for Ask AI failures (V2_UX_PLAN §6.2). */
object AskErrors {
    fun messageKo(e: Throwable): String = when (e) {
        is BridgeException.NotConfigured -> "PC 브리지를 연결하면 질문할 수 있어요"
        is BridgeException.WifiOnlyHold -> io.github.stopthinkingman.kirok.data.budget.WifiWait.ASK_BLOCKED
        is BridgeException.Offline -> "PC가 꺼져 있거나 Tailscale 연결이 끊겼어요"
        is BridgeException.Unauthorized -> "PC 브리지를 다시 연결해 주세요"
        is BridgeException.Unsupported -> "PC 브리지를 업데이트하면 사용할 수 있어요"
        is BridgeException.Api -> when (e.code) {
            "bad_request", "invalid_request" -> "질문을 다시 입력해 주세요"
            "unauthorized" -> "PC 브리지를 다시 연결해 주세요"
            "body_too_large" -> "녹음이 너무 길어 질문할 수 없어요"
            "busy" -> "이전 질문에 답하는 중이에요"
            "timeout" -> "시간이 너무 오래 걸려요 · 다시 시도해 주세요"
            else -> BridgeErrorCodes.messageKo(e.code, e.detail)
        }
        is java.net.SocketTimeoutException -> "시간이 너무 오래 걸려요 · 다시 시도해 주세요"
        else -> "질문에 답하지 못했어요: ${e.message.orEmpty()}"
    }
}

object BridgeErrorCodes {
    const val AUTH_EXPIRED = "auth_expired"
    const val RATE_LIMITED = "rate_limited"
    const val PROVIDER_UNAVAILABLE = "provider_unavailable"

    fun messageKo(code: String, detail: String? = null): String = when (code) {
        AUTH_EXPIRED -> "PC의 AI CLI 로그인이 만료되었습니다. PC에서 Claude, Codex, Antigravity(Gemini) 중 쓰는 도구에 다시 로그인해 주세요."
        RATE_LIMITED -> "구독 AI 사용 한도에 도달했습니다. 한도가 풀리면 자동으로 다시 요약합니다."
        PROVIDER_UNAVAILABLE -> "PC에 사용 가능한 요약 AI가 없습니다. PC에 CLI 설치·로그인 상태를 확인해 주세요."
        "timeout" -> "PC에서 요약이 시간 안에 끝나지 않았습니다. 자동으로 다시 시도합니다."
        "invalid_output" -> "요약 AI가 올바른 형식의 결과를 돌려주지 않았습니다. '다시 요약'으로 다른 모델을 시도해 보세요."
        "queue_full" -> "PC 브리지 작업 대기열이 가득 찼습니다. 잠시 후 자동으로 다시 시도합니다."
        "body_too_large" -> "전사문이 너무 길어 PC 브리지로 보낼 수 없습니다(2MB 초과)."
        "bad_request", "invalid_request" -> "요약 요청 형식 오류입니다. 앱을 업데이트해 주세요." + (detail?.let { " ($it)" } ?: "")
        "transcript_too_large" -> "전사문이 너무 길어 요약할 수 없습니다."
        else -> "요약 실패($code)" + (detail?.let { ": $it" } ?: "")
    }
}

/** What to do with a recording after a summary attempt failed. */
data class SummaryFailureDecision(
    val state: RecordingState,
    val reasonKo: String,
    /** Whether to notify the user (only when they must act). */
    val notifyUser: Boolean,
    /** Whether background retry should continue automatically. */
    val autoRetry: Boolean,
)

object SummaryFailurePolicy {
    fun decide(error: Throwable): SummaryFailureDecision = when (error) {
        is BridgeException.NotConfigured -> SummaryFailureDecision(
            RecordingState.SUMMARY_PENDING, "PC 브리지 미연결 · 설정에서 연결하면 요약됩니다", notifyUser = false, autoRetry = false,
        )
        // Defensive: the worker handles this itself (restores the rows, Wi-Fi kick, no retry timer).
        is BridgeException.WifiOnlyHold -> SummaryFailureDecision(
            RecordingState.SUMMARY_PENDING, "요약 대기 중", notifyUser = false, autoRetry = false,
        )
        is BridgeException.Offline -> SummaryFailureDecision(
            RecordingState.SUMMARY_PENDING,
            "PC가 꺼져 있거나 폰/PC의 Tailscale(VPN) 연결이 끊겼습니다 · 연결되면 자동으로 요약합니다",
            notifyUser = false, autoRetry = true,
        )
        is BridgeException.Unauthorized -> SummaryFailureDecision(
            RecordingState.NEEDS_ACTION, "PC 브리지 토큰이 거부되었습니다. 설정에서 다시 페어링해 주세요.", notifyUser = true, autoRetry = false,
        )
        is BridgeException.Api -> when (error.code) {
            BridgeErrorCodes.RATE_LIMITED, "timeout", "queue_full" -> SummaryFailureDecision(
                RecordingState.SUMMARY_PENDING, BridgeErrorCodes.messageKo(error.code), notifyUser = false, autoRetry = true,
            )
            BridgeErrorCodes.AUTH_EXPIRED, BridgeErrorCodes.PROVIDER_UNAVAILABLE -> SummaryFailureDecision(
                RecordingState.SUMMARY_PENDING, "${BridgeErrorCodes.messageKo(error.code)} 해결되면 자동으로 이어서 요약합니다.", notifyUser = true, autoRetry = true,
            )
            else -> if (error.httpCode >= 500) SummaryFailureDecision(
                RecordingState.SUMMARY_PENDING, BridgeErrorCodes.messageKo(error.code, error.detail), notifyUser = false, autoRetry = true,
            ) else SummaryFailureDecision(
                RecordingState.NEEDS_ACTION, BridgeErrorCodes.messageKo(error.code, error.detail), notifyUser = true, autoRetry = false,
            )
        }
        is io.github.stopthinkingman.kirok.data.model.SummaryParseException -> SummaryFailureDecision(
            RecordingState.NEEDS_ACTION, error.message ?: "요약 결과 형식 오류", notifyUser = true, autoRetry = false,
        )
        else -> SummaryFailureDecision(
            RecordingState.SUMMARY_PENDING, "요약 중 일시적 오류: ${error.message}", notifyUser = false, autoRetry = true,
        )
    }
}
