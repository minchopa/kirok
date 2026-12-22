package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.backup.BackupRows.str
import io.github.stopthinkingman.kirok.data.backup.BackupRows.with
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import kotlinx.serialization.json.JsonObject

/**
 * Accident-prevention rules applied to every restored row (BACKUP_PLAN §3, rule ids = test names). Pure; never trusts
 * the backup's own run-time values (R-4): state, auto-eligibility and approvals are always overwritten.
 */
object RestoreNormalizer {
    const val SUMMARY_AGAIN = "복원된 녹음 · 요약을 다시 요청해 주세요"
    const val UNPROCESSED = "복원된 녹음 · 직접 선택하면 처리합니다"
    const val SUMMARY_FAILED = "복원됨 · 다시 생성해 주세요"

    /**
     * B1/B2/B6. [mediaUri] is a placeholder or an app-private copy, never the backup's URI. Tombstones are decided by
     * `deletedAtMs` (not the `stateReason` text) and re-purged, so a tampered tombstone can never carry content or a queue
     * state.
     */
    fun recording(r: RecordingEntity, mediaUri: String): RecordingEntity {
        val clean = r.copy(
            mediaUri = mediaUri, interactionId = null, remoteFileName = null, bridgeJobId = null, attempts = 0,
            autoEligible = false, searchExtra = null,
        )
        if (clean.deletedAtMs != null) return RecordingDeleter.purged(clean, clean.updatedAtMs).copy(remoteFileName = null)
        return when {
            clean.transcriptText == null -> clean.copy(state = RecordingState.SKIPPED, stateReason = UNPROCESSED)
            clean.state == RecordingState.DONE -> clean.copy(stateReason = null)
            // D-4: a summary that was still pending is never re-requested automatically; the user taps (retryTarget).
            else -> clean.copy(state = RecordingState.NEEDS_ACTION, stateReason = SUMMARY_AGAIN)
        }
    }

    /** B2 for `summaries`: a result → DONE; no result → FAILED so `SummaryStore.pending()` never picks it up. */
    fun summary(o: JsonObject): JsonObject {
        val done = o.str("resultJson") != null
        return o.with(
            "state" to if (done) SummaryEntity.STATE_DONE else SummaryEntity.STATE_FAILED,
            "stateReason" to if (done) null else SUMMARY_FAILED,
            "bridgeJobId" to null, "idempotencyKey" to null, "attempts" to 0L,
        )
    }

    /**
     * B3: only MediaStore folders, only as new rows, with every gate that could open automatic processing reset: the
     * cut-off is the restore time, nothing approved, no confirmed past cut-off. SAF (tree grants do not travel) → null.
     */
    fun source(s: WatchSourceEntity, nowMs: Long): WatchSourceEntity? {
        if (s.kind != WatchSourceEntity.KIND_MEDIASTORE || s.removedAtMs != null) return null
        return s.copy(
            treeUri = null,
            cutoffMs = nowMs, cutoffPreset = WatchSourceEntity.PRESET_NOW, cutoffConfirmedAtMs = null,
            approvedUrisJson = null, approvedListOnly = false, lastScanMs = null, lastError = null,
        )
    }
}
