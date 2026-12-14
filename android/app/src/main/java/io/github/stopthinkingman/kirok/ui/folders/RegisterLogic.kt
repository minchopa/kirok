package io.github.stopthinkingman.kirok.ui.folders

import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.worker.IngestCandidate

/** What a picked tree becomes (V3_PLAUD_PLAN.md §3.3 table). Pure. */
object RegisterPlanner {
    data class Target(val kind: String, val volume: String?, val relativePath: String?, val treeUri: String, val displayName: String)

    /**
     * Internal storage, or an SD card MediaStore indexes → MEDIASTORE (+ tree kept for the auxiliary scan).
     * Anything else (USB, cloud, other providers) → SAF.
     */
    fun plan(treeUri: String, authority: String?, treeDocId: String?, mediaVolumes: Set<String>): Target {
        val loc = SourceRules.locationFromTreeDocId(authority, treeDocId)
        val name = treeDocId?.substringAfter(':')?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null }
            ?: if (loc != null) "내장 저장소" else "폴더"
        if (loc != null && loc.second.isNotEmpty()) {
            val (volume, rel) = loc
            val indexed = volume == SourceRules.PRIMARY || mediaVolumes.any { it.equals(volume, ignoreCase = true) }
            if (indexed) return Target(WatchSourceEntity.KIND_MEDIASTORE, volume, rel, treeUri, name)
        }
        return Target(WatchSourceEntity.KIND_SAF, null, null, treeUri, name)
    }

    /** Discovered MediaStore folder (no tree) → MEDIASTORE on internal storage. */
    fun forFolder(path: String) = Target(
        WatchSourceEntity.KIND_MEDIASTORE, SourceRules.PRIMARY, FolderRules.normalize(path), "", FolderRules.displayName(path),
    )
}

/** Count/duration/cost shown in the past cut-off sheet (§4.5): metadata only, no hashing. */
data class BackfillEstimate(
    val count: Int,
    val knownMs: Long,
    val unknownDuration: Int,
    val costMicros: Long,
    val remainingMicros: Long,
) {
    /** Auto processing only when every duration is known and the estimate fits the remaining budget. */
    val autoAllowed: Boolean get() = count > 0 && unknownDuration == 0 && costMicros <= remainingMicros

    val blockReason: String?
        get() = when {
            count == 0 -> null
            unknownDuration > 0 -> "길이 확인 필요 ${unknownDuration}개 · 비용은 확인 후 표시"
            costMicros > remainingMicros -> "예상 비용이 이번 달 남은 예산을 넘습니다"
            else -> null
        }

    companion object {
        fun of(files: List<IngestCandidate>, budgetMicros: Long, spentMicros: Long, guard: BudgetGuard = BudgetGuard()): BackfillEstimate {
            val known = files.filter { it.durationMs > 0 }
            val ms = known.sumOf { it.durationMs }
            return BackfillEstimate(
                count = files.size,
                knownMs = ms,
                unknownDuration = files.size - known.size,
                costMicros = known.sumOf { guard.estimateMicros(it.durationMs) },
                remainingMicros = (budgetMicros - spentMicros).coerceAtLeast(0),
            )
        }
    }
}
