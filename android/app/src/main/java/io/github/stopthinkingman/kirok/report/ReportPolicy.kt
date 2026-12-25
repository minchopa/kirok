package io.github.stopthinkingman.kirok.report

import android.system.ErrnoException
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.ReportCode.*
import kotlinx.coroutines.TimeoutCancellationException
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException

/**
 * Which failures may be a defect of this app and are reported, and which are the user's network, key, limits or choice.
 * Pure. Looks at types and numbers of an exception, never at its message.
 */
object ReportPolicy {
    /** The same everywhere: nothing here is news to the developer. */
    private val NETWORK_SKIP = setOf(
        WIFI_WAIT, NOT_CONFIGURED, OFFLINE, AUTH, AUTH_EXPIRED, PAYMENT, PRECONDITION, RATE_LIMITED, UNSUPPORTED, NO_SPACE,
    )
    private val REQUEST = setOf(BAD_REQUEST, HTTP_4XX, HTTP_5XX, TIMEOUT, BAD_RESPONSE)

    private val TRANSCRIBE_SKIP = setOf(
        WIFI_WAIT, CHARGE_WAIT, NO_CONSENT, BRIDGE_CHANGED, ENGINE_NOT_READY, TOO_LONG, BUDGET_EXCEEDED, AUDIO_MISSING, AUDIO_PERMISSION,
        FOLDER_HOLD, ENGINE_CHANGED, NO_SPACE,
    )
    // LOST_RESPONSE: see decide().
    private val TRANSCRIBE_REPORT = setOf(OUT_OF_MEMORY, LOST_RESPONSE)

    /** MAI only: turning the recording into a file to send happens on this phone, like a transcription on it. */
    private val MAI_CONVERSION = setOf(CONVERT_FAILED, CONVERT_INVALID, CONVERTED_TOO_LARGE, EMPTY_AUDIO, UNSUPPORTED_PCM)

    private val BRIDGE_SKIP = NETWORK_SKIP + setOf(
        QUEUE_FULL, BUSY, PROVIDER_UNAVAILABLE, BODY_TOO_LARGE, NOT_FOUND, TEMPLATE_MISSING,
    )
    private val BRIDGE_REPORT = REQUEST + setOf(INVALID_OUTPUT, SUMMARY_PARSE)

    private class Rows(val report: Set<ReportCode>, val skip: Set<ReportCode>)

    private val TABLE: Map<ReportDomain, Rows> = mapOf(
        ReportDomain.TRANSCRIBE_GEMINI to Rows(
            TRANSCRIBE_REPORT + REQUEST + setOf(INTERACTION_FAILED, EMPTY_AUDIO, FILE_FAILED, FILE_TIMEOUT, POLL_TIMEOUT, NOT_FOUND),
            TRANSCRIBE_SKIP + NETWORK_SKIP + INTERACTION_GONE,
        ),
        ReportDomain.TRANSCRIBE_MAI to Rows(
            TRANSCRIBE_REPORT + REQUEST + setOf(
                NOT_FOUND, BODY_TOO_LARGE, INVALID_AUDIO, CONVERT_FAILED, CONVERTED_TOO_LARGE, CONVERT_INVALID, EMPTY_AUDIO, UNSUPPORTED_PCM, STORE,
            ),
            TRANSCRIBE_SKIP + NETWORK_SKIP + setOf(BAD_ENDPOINT, AUDIO_TOO_LARGE, NO_AUDIO),
        ),
        ReportDomain.TRANSCRIBE_ONDEVICE to Rows(
            TRANSCRIBE_REPORT + setOf(MODEL_UNKNOWN, AUDIO_DECODE, ENGINE_FAILED, VAD_UNKNOWN, ENGINE_UNSUPPORTED, HASH_MISMATCH),
            TRANSCRIBE_SKIP + setOf(MODEL_NOT_READY, VAD_MISSING, DOWNLOAD_FAILED),
        ),
        ReportDomain.TRANSCRIBE_PC to Rows(
            TRANSCRIBE_REPORT + REQUEST + setOf(UPLOAD_FAILED, TRANSCRIBE_FAILED, TRANSCRIBE_TIMEOUT, JOB_FAILED),
            TRANSCRIBE_SKIP + NETWORK_SKIP + setOf(TRANSCRIBE_DISABLED, TRANSCRIBE_BUSY, BODY_TOO_LARGE, JOB_MISSING, STILL_RUNNING),
        ),
        ReportDomain.SUMMARY to Rows(BRIDGE_REPORT, BRIDGE_SKIP),
        ReportDomain.CORRECT to Rows(BRIDGE_REPORT, BRIDGE_SKIP),
        ReportDomain.ASK to Rows(BRIDGE_REPORT, BRIDGE_SKIP),
        ReportDomain.BACKUP_PC to Rows(
            REQUEST + setOf(
                LENGTH_REQUIRED, HASH_MISMATCH, INCOMPLETE_BODY, MISSING_OBJECTS, BACKUP_FAILED, TOO_LARGE, STAGING, EXPORT_FAILED, CORRUPT,
            ),
            NETWORK_SKIP + setOf(
                BACKUP_DISABLED, AUDIO_DISABLED, BACKUP_QUOTA_EXCEEDED, BUSY, UNSUPPORTED_FORMAT, SUSPICIOUS_SHRINK, BODY_TOO_LARGE, NOT_FOUND,
                SECRET, KEY_LOST, PASSWORD, FOLDER_LOST,
            ),
        ),
        ReportDomain.BACKUP_DRIVE to Rows(
            REQUEST + setOf(AUTH_CONFIG, FILE_ID, TOO_LARGE, STAGING, EXPORT_FAILED, MISSING_OBJECTS, HASH_MISMATCH, CORRUPT),
            NETWORK_SKIP + setOf(
                NEEDS_RECONNECT, QUOTA_FULL, NO_GMS, AUTH_OTHER, SESSION_EXPIRED, NOT_FOUND, BUSY, SECRET, KEY_LOST, PASSWORD, FOLDER_LOST,
            ),
        ),
        ReportDomain.DIARIZE to Rows(
            setOf(FAILED),
            setOf(
                INTERRUPTED, NO_MODEL, TOO_LONG, NO_SPACE, NO_MEMORY, NO_SPEAKERS, NO_AUDIO, TRANSCRIPT_CHANGED, HAS_NAMES, OFF, CANCELLED, TIME_LIMIT,
            ),
        ),
        ReportDomain.VOICE to Rows(setOf(TIMEOUT, DECODE, EMBED, STORE), setOf(TOO_SHORT, INCONSISTENT, AUDIO_OPEN)),
        ReportDomain.UPDATE to Rows(setOf(HASH_MISMATCH, INSTALL_FAILED), NETWORK_SKIP + DOWNLOAD_FAILED),
        ReportDomain.DB to Rows(setOf(MIGRATION_FAILED), setOf(NO_SPACE)),
        ReportDomain.CRASH to Rows(setOf(UNCAUGHT, NATIVE_EXIT, ANR), emptySet()),
    )

    /** The code to report, or null for a failure that is not reported. */
    fun decide(
        domain: ReportDomain, code: ReportCode, httpStatus: Int? = null, error: Throwable? = null, model: ReportModel? = null,
    ): ReportCode? {
        val rows = TABLE.getValue(domain)
        if (code in rows.skip) return null
        // A crash has happened, whatever it was.
        if (domain == ReportDomain.CRASH) return if (code in rows.report) code else OTHER
        if (domain.network && httpStatus in setOf(401, 402, 403, 429)) return null
        // A model name the user typed may not exist. Sound the server cannot read is ours all the same.
        if (model == ReportModel.CUSTOM && httpStatus in setOf(400, 404) && code != INVALID_AUDIO) return null
        // The log of what was sent is a file of this app: neither the connection nor the user can lose it.
        val log = domain == ReportDomain.TRANSCRIBE_MAI && code == STORE
        val network = domain.network && !log && !(domain == ReportDomain.TRANSCRIBE_MAI && code in MAI_CONVERSION)
        if (error != null && environment(error, network, missing = !log)) return null
        // Without a cause the process ended between sending and receiving: nothing to look into.
        if (code == LOST_RESPONSE && (error == null || causes(error).all { it is EngineException })) return null
        return if (code in rows.report) code else OTHER
    }

    /** [network]: the work was one of the network, where an IOException is about the connection. [missing]: a file that is not there is one of the user. */
    private fun environment(error: Throwable, network: Boolean, missing: Boolean): Boolean {
        if (error is CancellationException && error !is TimeoutCancellationException) return true
        return causes(error).any {
            it is WifiOnlyHoldException || it is android.database.sqlite.SQLiteFullException ||
                it is ErrnoException && it.errno == NO_SPACE_LEFT ||
                missing && it is FileNotFoundException || network && it is IOException
        }
    }

    /** [error] and its causes, outermost first, each once: a chain can be a circle. */
    fun causes(error: Throwable): List<Throwable> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return generateSequence(error) { it.cause }.take(MAX_CAUSES).takeWhile(seen::add).toList()
    }

    private const val MAX_CAUSES = 10
    /** ENOSPC. */
    private const val NO_SPACE_LEFT = 28
}
