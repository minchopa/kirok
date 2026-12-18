package io.github.stopthinkingman.kirok.network.gdrive

/**
 * Google Drive failures. Messages never carry a token, an Authorization header, a resumable session URI or an account
 * email (§3.1, §4.4): the transport builds them from fixed text and an HTTP status / error reason only.
 */
sealed class DriveException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** Google Play services is missing or the auth client is not usable on this device. */
    class Unavailable(val reason: String) : DriveException("Google Play 서비스를 사용할 수 없습니다")
    /** 401 twice, or consent required (needs the user to connect again). */
    class NeedsReconnect : DriveException("Google Drive 연결이 필요합니다")
    /** 403 storageQuotaExceeded. */
    class QuotaFull : DriveException("Google Drive 저장 공간이 부족합니다")
    /** A resumable upload session is gone (404): start a new session. */
    class Expired : DriveException("업로드 세션이 만료되었습니다")
    class Offline(cause: Throwable?) : DriveException("Google Drive에 연결할 수 없습니다", cause)
    class Api(val httpCode: Int, val reason: String?) : DriveException("Google Drive 요청 실패 ($httpCode${reason?.let { " $it" } ?: ""})")
    class Protocol(message: String) : DriveException(message)
}

/**
 * Why Google Drive auth is unusable, from a [io.github.stopthinkingman.kirok.data.gdrive.TokenResult.Unavailable]
 * reason (`no_gms`, `auth_<Play services status code>`, `auth_error`). Pure: no Play services classes, so it is unit
 * tested on the JVM. Status codes are `CommonStatusCodes` values (stable public constants).
 */
sealed class DriveAuthIssue {
    /** Google Play services is missing or unusable on this device. */
    object NoPlayServices : DriveAuthIssue()
    /** Cloud Console setup does not match this build (DEVELOPER_ERROR 10: package name / SHA-1 / OAuth client). */
    data class Config(val code: Int) : DriveAuthIssue()
    /** NETWORK_ERROR 7 / TIMEOUT 15. */
    data class Network(val code: Int) : DriveAuthIssue()
    /** The user closed the consent screen (CANCELED 16). */
    data class Canceled(val code: Int) : DriveAuthIssue()
    /** Any other Play services status code. */
    data class Other(val code: Int) : DriveAuthIssue()
    /** A failure that carried no status code. */
    object Unknown : DriveAuthIssue()
}

object DriveErrors {
    const val NO_GMS = "no_gms"
    const val AUTH_PREFIX = "auth_"
    const val AUTH_UNKNOWN = "auth_error"

    private const val NETWORK_ERROR = 7
    private const val DEVELOPER_ERROR = 10
    private const val TIMEOUT = 15
    private const val CANCELED = 16

    fun authReason(statusCode: Int): String = AUTH_PREFIX + statusCode

    fun classifyAuth(reason: String): DriveAuthIssue {
        if (reason == NO_GMS) return DriveAuthIssue.NoPlayServices
        val code = reason.takeIf { it.startsWith(AUTH_PREFIX) }?.removePrefix(AUTH_PREFIX)?.toIntOrNull()
            ?: return DriveAuthIssue.Unknown
        return when (code) {
            DEVELOPER_ERROR -> DriveAuthIssue.Config(code)
            NETWORK_ERROR, TIMEOUT -> DriveAuthIssue.Network(code)
            CANCELED -> DriveAuthIssue.Canceled(code)
            else -> DriveAuthIssue.Other(code)
        }
    }

    /**
     * Consent-screen outcome (§3.1), pure. [resultOk]: the activity result was RESULT_OK. [statusCode]: the Play
     * services status parsed from the result intent (null when the intent parsed fine or there was nothing to parse;
     * [parseFailed] true when parsing threw without a status code). Returns null for success, otherwise a reason:
     * a real status code wins over the result code (a setup error can come back with a non-OK result), and only
     * "no status + not OK" or status 16 counts as the user canceling.
     */
    fun consentFailure(resultOk: Boolean, statusCode: Int?, parseFailed: Boolean = false): String? = when {
        statusCode != null -> authReason(statusCode)
        parseFailed && resultOk -> AUTH_UNKNOWN
        !resultOk -> authReason(CANCELED)
        else -> null
    }

    /**
     * User-facing connect / manual-backup text for an auth failure (§3.1): shows only the numeric Play services status
     * code (never an account, token or exception body), so a setup problem is not hidden behind "no Play services".
     */
    fun connectMessageKo(reason: String): String = when (val issue = classifyAuth(reason)) {
        DriveAuthIssue.NoPlayServices -> "이 기기에는 Google Play 서비스가 없어 Drive 백업을 쓸 수 없습니다. 파일 백업을 사용해 주세요"
        is DriveAuthIssue.Config -> "Google Drive 인증 설정 오류 (코드 ${issue.code})"
        is DriveAuthIssue.Network -> "네트워크 문제로 Google Drive 인증에 실패했습니다 (코드 ${issue.code})"
        is DriveAuthIssue.Canceled -> "Google Drive 연결을 취소했습니다 (코드 ${issue.code})"
        is DriveAuthIssue.Other -> "Google Drive 인증 오류 (코드 ${issue.code})"
        DriveAuthIssue.Unknown -> "Google Drive 인증 오류"
    }

    fun messageKo(e: Throwable): String = when (e) {
        is DriveException.NeedsReconnect -> "Google Drive 연결이 필요합니다"
        is DriveException.QuotaFull -> "Google Drive 저장 공간이 부족합니다"
        is DriveException.Unavailable -> connectMessageKo(e.reason)
        is DriveException.Offline -> "Google Drive에 연결할 수 없습니다. 네트워크를 확인해 주세요"
        is DriveException.Expired -> "업로드가 만료되었습니다. 다시 시도합니다"
        is DriveException.Api -> "Google Drive 요청에 실패했습니다 (${e.httpCode})"
        is io.github.stopthinkingman.kirok.data.backup.BackupException -> e.message ?: "백업 실패"
        else -> "Google Drive 백업 실패"
    }
}
