package io.github.stopthinkingman.kirok.network

import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.model.SummaryParseException
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.gdrive.DriveAuthIssue
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.stt.BridgeLocalSttClient
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportCode.*
import io.github.stopthinkingman.kirok.report.ReportModel
import io.github.stopthinkingman.kirok.report.ReportPolicy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Failures in the words of an error report. What a server wrote is compared here with fixed lists and goes no further: out
 * comes a [ReportCode], [OTHER] for anything not on the list.
 */
object ReportCodes {
    class Failure(val code: ReportCode, val httpStatus: Int? = null)

    fun http(status: Int): ReportCode = when (status) {
        400 -> BAD_REQUEST
        401, 403 -> AUTH
        402 -> PAYMENT
        404 -> NOT_FOUND
        408 -> TIMEOUT
        429 -> RATE_LIMITED
        in 400..499 -> HTTP_4XX
        in 500..599 -> HTTP_5XX
        else -> OTHER
    }

    /** A built-in model by its id; whatever else was chosen or typed in is [ReportModel.CUSTOM]. */
    fun model(id: String): ReportModel = ReportModel.entries.find { it.wire == id } ?: ReportModel.CUSTOM

    // ---- Gemini

    /**
     * A refusal of Gemini. An unusable key and a project without billing are no fault of the request, though they can come as 400.
     * Interactions API: `error.code` is a word (aistudio.google.com/docs/api-errors, read 2026-12-24: failed_precondition 400,
     * authentication 401, payment_required 402, permission_denied 403). Files API: Google's common form with
     * `error.status` and `error.details[].reason` (google.aip.dev/193, google/api/error_reason.proto); an invented key was answered
     * with 400, INVALID_ARGUMENT, API_KEY_INVALID on 2026-12-24. So did the Interactions API, not in its own form but in this one
     * inside a list.
     */
    fun gemini(status: Int, body: String): ReportCode {
        if (status != 400) return http(status)
        val answer = parse(body).let { if (it is JsonArray) it.firstOrNull() else it }
        val error = (answer as? JsonObject)?.get("error") as? JsonObject ?: return BAD_REQUEST
        val reasons = (error["details"] as? JsonArray).orEmpty().map { (it as? JsonObject)?.text("reason") }
        return when {
            "API_KEY_INVALID" in reasons -> AUTH
            error.text("code") in setOf("authentication", "permission_denied") -> AUTH
            error.text("code") == "payment_required" -> PAYMENT
            error.text("code") == "failed_precondition" || error.text("status") == "FAILED_PRECONDITION" -> PRECONDITION
            else -> BAD_REQUEST
        }
    }

    // ---- MAI

    /** [badAudio]: the server said it cannot read the sound, which this app made. An Azure address is typed in by the user. */
    fun mai(status: Int, azure: Boolean, badAudio: Boolean): ReportCode = when {
        status == 400 && badAudio -> INVALID_AUDIO
        azure && (status == 400 || status == 404) -> BAD_ENDPOINT
        status == 413 -> BODY_TOO_LARGE
        else -> http(status)
    }

    // ---- PC bridge

    private val BRIDGE = mapOf(
        "auth_expired" to AUTH_EXPIRED, "unauthorized" to AUTH, "rate_limited" to RATE_LIMITED, "queue_full" to QUEUE_FULL, "busy" to BUSY,
        "provider_unavailable" to PROVIDER_UNAVAILABLE, "invalid_output" to INVALID_OUTPUT, "timeout" to TIMEOUT,
        "bad_request" to BAD_REQUEST, "invalid_request" to BAD_REQUEST, "body_too_large" to BODY_TOO_LARGE,
        "transcript_too_large" to BODY_TOO_LARGE, "not_found" to NOT_FOUND,
    )
    private val BACKUP = BRIDGE + mapOf(
        "backup_disabled" to BACKUP_DISABLED, "audio_disabled" to AUDIO_DISABLED, "backup_quota_exceeded" to BACKUP_QUOTA_EXCEEDED,
        "unsupported_format" to UNSUPPORTED_FORMAT, "suspicious_shrink" to SUSPICIOUS_SHRINK, "length_required" to LENGTH_REQUIRED,
        "hash_mismatch" to HASH_MISMATCH, "incomplete_body" to INCOMPLETE_BODY, "missing_objects" to MISSING_OBJECTS,
        "backup_failed" to BACKUP_FAILED,
    )
    private val TRANSCRIBE = mapOf(
        "transcribe_disabled" to TRANSCRIBE_DISABLED, "transcribe_busy" to TRANSCRIBE_BUSY, "bad_request" to BAD_REQUEST,
        "body_too_large" to BODY_TOO_LARGE, "upload_failed" to UPLOAD_FAILED, "transcribe_failed" to TRANSCRIBE_FAILED,
        "transcribe_timeout" to TRANSCRIBE_TIMEOUT, "unauthorized" to AUTH,
    )

    /** An answer of the bridge to a transcription. Without the bridge's own code, 502–504 come from the proxy before a PC that is off. */
    fun pcTranscribe(status: Int, body: String): ReportCode {
        val code = (parse(body) as? JsonObject)?.text("error_code") ?: return if (status in 502..504) OFFLINE else http(status)
        return TRANSCRIBE[code] ?: OTHER
    }

    /** A job the bridge took on and could not finish. */
    fun pcJob(errorCode: String?): ReportCode = errorCode?.let(TRANSCRIBE::get) ?: JOB_FAILED

    /** Summaries, corrections and questions. */
    fun bridge(e: Throwable): Failure = bridge(e, BRIDGE)

    private fun bridge(e: Throwable, known: Map<String, ReportCode>): Failure = when (e) {
        is BridgeException.NotConfigured -> Failure(NOT_CONFIGURED)
        is BridgeException.WifiOnlyHold -> Failure(WIFI_WAIT)
        is BridgeException.Offline -> Failure(OFFLINE)
        is BridgeException.Unauthorized -> Failure(AUTH, e.code)
        is BridgeException.Unsupported -> Failure(UNSUPPORTED, e.httpCode)
        is BridgeException.Protocol -> Failure(e.reportCode)
        // "http_N" is the client's own word for an answer without a code.
        is BridgeException.Api -> Failure(known[e.code] ?: if (e.code == "http_${e.httpCode}") http(e.httpCode) else OTHER, e.httpCode)
        is SummaryParseException -> Failure(SUMMARY_PARSE)
        else -> Failure(OTHER)
    }

    // ---- backup

    fun backupPc(e: Throwable): Failure = if (e is BackupException) Failure(backup(e)) else bridge(e, BACKUP)

    fun backupDrive(e: Throwable): Failure = when (e) {
        is BackupException -> Failure(backup(e))
        is DriveException.Unavailable -> Failure(driveAuth(e.reason))
        is DriveException.NeedsReconnect -> Failure(NEEDS_RECONNECT)
        is DriveException.QuotaFull -> Failure(QUOTA_FULL)
        is DriveException.Expired -> Failure(SESSION_EXPIRED)
        is DriveException.Offline -> Failure(OFFLINE)
        is DriveException.Api -> Failure(http(e.httpCode), e.httpCode)
        is DriveException.Protocol -> Failure(BAD_RESPONSE)
        else -> Failure(OTHER)
    }

    fun driveAuth(reason: String): ReportCode = when (DriveErrors.classifyAuth(reason)) {
        DriveAuthIssue.NoPlayServices -> NO_GMS
        is DriveAuthIssue.Config -> AUTH_CONFIG
        is DriveAuthIssue.Network -> OFFLINE
        is DriveAuthIssue.Canceled, is DriveAuthIssue.Other, DriveAuthIssue.Unknown -> AUTH_OTHER
    }

    /** While a backup is made. In a restore a broken file is most likely the one the user picked. */
    private fun backup(e: BackupException): ReportCode = when (e) {
        is BackupException.SecretLeak -> SECRET
        is BackupException.NoSpace -> NO_SPACE
        is BackupException.Busy -> BUSY
        is BackupException.KeyLost -> KEY_LOST
        is BackupException.WrongPassword -> PASSWORD
        is BackupException.FolderLost -> FOLDER_LOST
        is BackupException.WifiOnly -> WIFI_WAIT
        is BackupException.ExportFailed -> EXPORT_FAILED
        is BackupException.NotABackup, is BackupException.NewerFormat -> CORRUPT
        is BackupException.Corrupt -> when (e.reason) {
            "missing_objects", "missing_object" -> MISSING_OBJECTS
            "staging" -> STAGING
            "file_id" -> FILE_ID
            "too_large" -> TOO_LARGE
            "hash_mismatch" -> HASH_MISMATCH
            else -> CORRUPT
        }
    }

    // ---- transcription

    fun transcribe(e: Throwable): Failure = when (e) {
        is EngineException -> Failure(e.reportCode, e.code)
        is GeminiException.Auth -> Failure(AUTH, e.code)
        is GeminiException.Http -> Failure(e.reportCode, e.code)
        is GeminiException.InteractionFailed -> Failure(INTERACTION_FAILED)
        is GeminiException.InteractionGone -> Failure(INTERACTION_GONE)
        is GeminiException.FileProcessingFailed -> Failure(e.reportCode)
        is GeminiException.Timeout -> Failure(FILE_TIMEOUT)
        is GeminiException.PollTimeout -> Failure(POLL_TIMEOUT)
        is GeminiException.Network -> Failure(OFFLINE)
        is GeminiException.Protocol -> Failure(BAD_RESPONSE)
        is BridgeLocalSttClient.MissingJob -> Failure(JOB_MISSING)
        is SerializationException -> Failure(BAD_RESPONSE)
        else -> Failure(if (ReportPolicy.causes(e).any { it is OutOfMemoryError }) OUT_OF_MEMORY else OTHER)
    }

    private fun parse(body: String): JsonElement? = runCatching { Json.parseToJsonElement(body) }.getOrNull()
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
