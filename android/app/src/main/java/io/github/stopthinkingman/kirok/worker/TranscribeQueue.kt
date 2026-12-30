package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.data.db.QueueRow
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.gemini.GeminiException
import io.github.stopthinkingman.kirok.network.stt.AutoSend
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.network.stt.EngineRef
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.report.ReportCode

/**
 * Pure rules of the single, serial transcription queue (`kirok_queue`).
 * One [TranscribeWorker] drains every runnable recording one at a time, so the budget
 * check/reservation of one recording can never race with another's.
 */
object TranscribeQueue {
    const val UNIQUE_NAME = "kirok_queue"
    const val RETRY_KICK_NAME = "kirok_retry_kick"
    const val WIFI_KICK_NAME = "kirok_wifi_kick"
    const val CONNECTED_KICK_NAME = "kirok_connected_kick"
    const val CHARGE_KICK_NAME = "kirok_charge_kick"
    /** For failures nobody foresaw. What certainly cost nothing is tried for 48 hours instead ([RetryBook]). */
    const val MAX_ATTEMPTS = 6
    const val BASE_BACKOFF_MS = 60_000L
    const val MAX_BACKOFF_MS = 30 * 60_000L

    /** Deleting a recording also takes what was written down of its requests: that the file is gone then is no failure to report. */
    fun isFailure(e: EngineException, now: RecordingEntity?): Boolean = e.reportCode != ReportCode.STORE || now != null && now.deletedAtMs == null

    val RUNNABLE: Set<RecordingState> = setOf(
        RecordingState.QUEUED, RecordingState.UPLOADING, RecordingState.TRANSCRIBING, RecordingState.RETRYING,
    )

    /** DETECTED/SKIPPED are never picked; RETRYING with a transcript is a summary retry, not ours. */
    fun isRunnable(r: QueueRow): Boolean = r.state in RUNNABLE && !r.hasTranscript

    /**
     * Next recording to process in this pass. Each id is attempted at most once per pass (no hot loop on
     * an item that just went to RETRYING or waits for Wi‑Fi). Already-billed interactions (resume) first,
     * then oldest first.
     */
    fun <T : QueueRow> next(candidates: List<T>, attempted: Set<Long>, nowMs: Long): T? =
        candidates.filter { isRunnable(it) && it.id !in attempted && isDue(it, nowMs) }
            .minWithOrNull(compareBy<T>({ if (it.interactionId != null) 0 else 1 }, { it.id }))

    /**
     * RETRYING rows wait out their backoff, so chained/appended queue passes cannot burn through the
     * attempts of a transient 503/429 in seconds.
     */
    fun isDue(r: QueueRow, nowMs: Long): Boolean =
        r.state != RecordingState.RETRYING || dueAtMs(r) <= nowMs || nowMs < r.updatedAtMs // the clock was set back

    /** The five minutes after an answer that never came ([AutoSend]) are not a backoff: no attempt was counted. */
    fun dueAtMs(r: QueueRow): Long =
        r.updatedAtMs + if (r.stateReason == AutoSend.LATER_REASON) AutoSend.LATER_MS else backoffMs(r.attempts)

    /** Delay until the earliest RETRYING row becomes due, or null when none is waiting. */
    fun nextRetryDelayMs(candidates: List<QueueRow>, nowMs: Long): Long? =
        candidates.filter { isRunnable(it) && it.state == RecordingState.RETRYING }
            .minOfOrNull { if (isDue(it, nowMs)) 0L else dueAtMs(it) - nowMs }

    /** Exponential backoff for the delayed queue kick: 1, 2, 4, … minutes, capped at 30. */
    fun backoffMs(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 20)
        return minOf(BASE_BACKOFF_MS shl shift, MAX_BACKOFF_MS)
    }

    /**
     * Remote Gemini uploads that no longer belong to a resumable run and must be deleted: anything outside
     * the runnable states (NEEDS_ACTION after exhausted retries / timeouts, finished, skipped…). Runnable rows
     * are handled by their own processing (stale cleanup before re-upload, or delete after resume), except deleted
     * ones that have nothing to resume: nothing processes them while they are in the trash.
     */
    fun <T : QueueRow> orphanedRemoteFiles(rows: List<T>): List<T> =
        rows.filter { it.remoteFileName != null && (!isRunnable(it) || it.deletedAtMs != null && it.interactionId == null) }

    /**
     * "Wi‑Fi에서만" refused a request of the running transcription ([SendGate]; nothing was sent): back to waiting.
     * The attempts stay, and so does an upload already on Gemini (see [heldUpload]). Null when
     * the row was deleted, finished or taken over meanwhile.
     *  - `mai:` is booked right before its only request, which was refused: the reference goes (its charge is refunded).
     *  - `br:` stays: an earlier try of the same id may have reached the PC, which is asked first on resume.
     */
    fun heldForWifi(row: RecordingEntity, now: Long): RecordingEntity? {
        if (row.deletedAtMs != null || !isRunnable(row)) return null
        val unsent = row.interactionId?.startsWith("mai:") == true
        return row.copy(
            state = RecordingState.QUEUED, stateReason = WifiWait.REASON, updatedAtMs = now,
            interactionId = if (unsent) null else row.interactionId,
            costMicros = if (unsent) 0 else row.costMicros,
        )
    }

    /** The file a run held by "Wi‑Fi에서만" left on Gemini: the next run continues with it instead of uploading again. */
    fun heldUpload(row: RecordingEntity): String? = row.remoteFileName?.takeIf {
        row.state == RecordingState.QUEUED && row.interactionId == null && row.stateReason == WifiWait.REASON &&
            EngineRef.engineOf(it) == SttEngineId.GEMINI
    }

    /** The end of a recording in which nothing was said. */
    const val NO_SPEECH = SilenceCheck.REASON

    const val ENGINE_CHANGED = "전사 엔진이 변경되어 확인이 필요합니다"

    /** One that is transcribed and paid for, and only waits for its speakers, comes to its end with the engine it had. */
    fun holdForEngineChange(row: RecordingEntity, now: Long): RecordingEntity =
        if (!isRunnable(row) || row.interactionId != null || submissionUnknown(row) || row.stateReason == io.github.stopthinkingman.kirok.network.stt.MaiSplit.MATCHING) row
        else row.copy(state = RecordingState.NEEDS_ACTION, autoEligible = false,
            stateReason = ENGINE_CHANGED, updatedAtMs = now)

    const val LOST_RESPONSE = "전사 요청 전송 중 연결이 끊어졌습니다. 중복 과금 방지를 위해 확인 후 다시 시도해 주세요"

    /**
     * [rec] with its length, measured and saved when the row has none (some providers report 0). Unchanged when it
     * cannot be measured, or when the restored row has no audio here.
     */
    suspend fun withDuration(
        rec: RecordingEntity, measure: suspend (RecordingEntity) -> Long, save: suspend (Long) -> RecordingEntity?,
    ): RecordingEntity {
        if (rec.durationMs > 0 || io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(rec)) return rec
        val ms = measure(rec)
        if (ms <= 0) return rec
        return rec.copy(durationMs = save(ms)?.durationMs ?: ms)
    }

    fun submissionUnknown(r: QueueRow) =
        r.state == RecordingState.TRANSCRIBING && r.interactionId == null

    /** Only a confirmed deletion or a file this key cannot reach (404, 403) permits forgetting the name. */
    fun keepRemoteNameAfterDeleteFailure(failure: Throwable): Boolean =
        (failure as? GeminiException)?.fileGone != true

    /** Runs [delete]; true when the stored name may be forgotten. */
    suspend fun remoteNameSettled(delete: suspend () -> Unit): Boolean {
        val failure = runCatching { delete() }.exceptionOrNull() ?: return true
        return !keepRemoteNameAfterDeleteFailure(failure)
    }
}
