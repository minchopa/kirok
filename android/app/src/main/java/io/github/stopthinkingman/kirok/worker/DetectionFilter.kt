package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.util.MediaUris

/**
 * Upload gate ③ (V3_PLAUD_PLAN.md §4.3): re-evaluates an auto row against the **current** folder settings right
 * before the budget reservation and before submission (I1). Manual rows (autoEligible=false) are the user's explicit
 * choice and always pass. Closed by default: no migration yet, no source, a paused/removed source, or a cut-off
 * moved past the file → no automatic upload.
 */
object DetectionFilter {
    fun mayUpload(row: RecordingEntity, sources: List<WatchSourceEntity>, migrated: Boolean, installMs: Long): Boolean {
        if (!row.autoEligible) return true
        if (!migrated) return false
        val source = if (row.sourceId != null) {
            sources.firstOrNull { it.id == row.sourceId }
        } else {
            SourceRules.forRow(sources, row.relativePath, row.volume, row.mediaUri)
        } ?: return false
        val fromMediaStore = MediaUris.isMediaStore(row.mediaUri)
        val times = IngestGate.FileTimes(
            dateAddedMs = if (fromMediaStore) row.dateAddedSec * 1000 else null,
            modifiedMs = row.contentTimeMs ?: row.dateAddedSec.takeIf { it > 0 }?.times(1000),
            nameTimeMs = null,
        )
        val v = IngestGate.evaluate(times, source, installMs, globalAuto = true)
        return v is IngestGate.Verdict.Admit && v.auto
    }

    const val HOLD_REASON = "감지 폴더 설정이 바뀌어 자동 처리를 멈췄습니다 · 직접 선택하면 처리합니다"
}

object StabilityCheck {
    /** Size of a file at one moment. [modifiedMs] only when it was read from the file itself, not from a listing. */
    data class Sample(val bytes: Long, val modifiedMs: Long? = null)

    private const val LONG_UNTOUCHED_MS = 10 * 60_000L

    /**
     * A file is complete when its size is identical (and non-zero) on two consecutive samples and is the size the listing
     * gave. The listing of a file that is being written stays behind; when it does so for good, the file counts as complete
     * once it has not been written to for ten minutes.
     */
    fun complete(listedBytes: Long, first: Sample, second: Sample, nowMs: Long): Boolean =
        first.bytes > 0 && first.bytes == second.bytes &&
            (second.bytes == listedBytes || second.modifiedMs != null && nowMs - second.modifiedMs >= LONG_UNTOUCHED_MS)
}
