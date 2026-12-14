package io.github.stopthinkingman.kirok.data.index

import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.imports.ImportBatch
import io.github.stopthinkingman.kirok.data.imports.ImportItem
import io.github.stopthinkingman.kirok.data.imports.ImportRules
import io.github.stopthinkingman.kirok.worker.BulkCap

/**
 * v3.1 §2.7: from index selection to the existing import path (`importItem`, I6 sheet, SHA de-dup, tombstones,
 * budget reservation). Pure over [Port] so N1–N5 and N7 are JVM-tested.
 */
object IndexImport {
    interface Port {
        /** MediaMetadataRetriever fallback when MediaStore had no length. */
        fun durationMs(uri: String): Long
        /** SHA-256 of the content (null = unreadable). */
        fun hash(uri: String): String?
        suspend fun findByUri(uri: String): RecordingEntity?
        suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity?
        suspend fun findBySha(sha: String): RecordingEntity?
    }

    data class Staged(val batch: ImportBatch, val duplicatesInSelection: Int, val cancelled: Boolean = false)

    /**
     * The preparation step (both buttons, progress `12/40` + cancel): length (re-read when 0, else excluded — an
     * estimate of 0 would skip the reservation), SHA (tombstones and the DB trigger are SHA-based), existing match.
     * The same SHA twice in one selection keeps the first only.
     */
    suspend fun stage(
        selected: List<IndexedAudio>, port: Port, onProgress: (Int, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false },
    ): Staged {
        val items = mutableListOf<ImportItem>()
        val rejected = mutableListOf<Pair<String, ImportRules.Reject>>()
        val seen = HashSet<String>()
        var dupes = 0
        val list = selected.take(AudioIndex.MAX_SELECT)
        selected.drop(AudioIndex.MAX_SELECT).forEach { rejected += it.displayName to ImportRules.Reject.TOO_MANY }
        onProgress(0, list.size)
        for ((i, a) in list.withIndex()) {
            if (cancelled()) return Staged(ImportBatch(items, rejected), dupes, cancelled = true)
            val duration = if (a.durationMs > 0) a.durationMs else port.durationMs(a.uri)
            if (duration <= 0) { rejected += a.displayName to ImportRules.Reject.NO_DURATION; onProgress(i + 1, list.size); continue }
            val sha = port.hash(a.uri)
            if (sha == null) { rejected += a.displayName to ImportRules.Reject.UNREADABLE; onProgress(i + 1, list.size); continue }
            if (!seen.add(sha)) { dupes++; onProgress(i + 1, list.size); continue }
            val atPlace = port.findByUri(a.uri)
                ?: a.relativePath?.let { port.findByLocation(a.volume ?: KnownIndex.PRIMARY, it, a.displayName, a.sizeBytes) }
            // Red-team P1: a place match whose stored SHA differs is not this audio; the SHA owner (if any) wins, so a
            // recording already transcribed elsewhere shows as "이미 있는 녹음" instead of a revivable tombstone.
            val existing = if (atPlace != null && atPlace.audioSha256 != null && atPlace.audioSha256 != sha) port.findBySha(sha) ?: atPlace
                else atPlace ?: port.findBySha(sha)
            items += ImportItem(
                uri = a.uri, name = a.displayName, mimeType = a.mimeType, sizeBytes = a.sizeBytes, durationMs = duration,
                sha256 = sha, isCopy = false, existingId = existing?.id, existingDeleted = existing?.deletedAtMs != null,
                relativePath = a.relativePath, volume = a.volume, dateAddedSec = a.dateAddedMs / 1000, recordedAtMs = a.nameTimeMs,
                reviveApproved = false,
            )
            onProgress(i + 1, list.size)
        }
        return Staged(ImportBatch(items, rejected), dupes)
    }

    /** "목록에만 담기": new files only. Live duplicates and deleted recordings are skipped (counted). */
    fun listOnly(batch: ImportBatch): List<ImportItem> = batch.items.filter { it.existingId == null }

    /** "전사 시작": new files + only the deleted recordings the user ticked ([revive] = their existing ids). */
    fun toStart(batch: ImportBatch, revive: Set<Long>): List<ImportItem> =
        batch.items.filter { it.existingId == null } +
            batch.items.filter { it.existingId != null && it.existingDeleted && it.existingId in revive }.map { it.copy(reviveApproved = true) }

    data class Confirm(
        val newCount: Int,
        val liveDuplicates: Int,
        val deleted: Int,
        val totalMs: Long,
        val costMicros: Long,
        val remainingMicros: Long,
        val canStart: Boolean,
        val blockReason: String?,
        /** I5 exceeded: the sheet shows an extra tick-box that must be ticked. */
        val needsBulkAck: Boolean,
    )

    /**
     * The I6 sheet with real numbers. "전사 시작" is off when the estimate exceeds the remaining budget (N7; every item
     * still passes `claimUpload` later), without a Gemini key, or above I5 until the extra tick is given.
     */
    fun confirm(
        batch: ImportBatch, revive: Set<Long>, spentMicros: Long, budgetMicros: Long, geminiConfigured: Boolean, bulkAck: Boolean,
        guard: BudgetGuard = BudgetGuard(), notReadyReason: String? = null,
    ): Confirm {
        val start = toStart(batch, revive)
        val totalMs = start.sumOf { it.durationMs }
        val cost = start.sumOf { guard.estimateMicros(it.durationMs) }
        val remaining = budgetMicros - spentMicros
        val bulk = BulkCap.exceeded(start.size, totalMs)
        val reason = when {
            start.isEmpty() -> "전사할 새 녹음이 없어요"
            !geminiConfigured -> notReadyReason ?: "설정에서 API 키를 입력해 주세요"
            guard.microsPerMinute > 0 && cost > remaining -> "예상 비용 ${Money.format(cost)}이 이번 달 남은 예산 ${Money.format(maxOf(remaining, 0))}을 넘어요"
            bulk && !bulkAck -> "아래 확인을 체크해 주세요"
            else -> null
        }
        return Confirm(
            newCount = batch.items.count { it.existingId == null },
            liveDuplicates = batch.items.count { it.existingId != null && !it.existingDeleted },
            deleted = batch.items.count { it.existingId != null && it.existingDeleted },
            totalMs = totalMs, costMicros = cost, remainingMicros = remaining,
            canStart = reason == null, blockReason = reason, needsBulkAck = bulk,
        )
    }

    /** "37개 담음 · 이미 있는 3개 제외". */
    fun listOnlyMessage(added: Int, skipped: Int) = "${added}개 담음" + if (skipped > 0) " · 이미 있는 ${skipped}개 제외" else ""
}
