package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.util.MediaUris
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.time.ZoneId

/** A file found by a MediaStore query or a SAF walk (Android-free). */
data class IngestCandidate(
    val uri: String,
    val displayName: String,
    /** MediaStore RELATIVE_PATH, or the folder part of a SAF document id when it is a storage location. */
    val relativePath: String?,
    val volume: String?,
    val mimeType: String?,
    val sizeBytes: Long,
    val durationMs: Long,
    /** MediaStore DATE_ADDED in ms; null for SAF. */
    val dateAddedMs: Long?,
    val modifiedMs: Long?,
    val isPending: Boolean = false,
    val fromSaf: Boolean = false,
)

data class IngestResult(
    val queued: Int = 0,
    val held: Int = 0,
    val skipped: Int = 0,
    val blocked: Int = 0,
    /** Left out for now: still being written, or not readable. A later scan looks at them again ([RescanBook]). */
    val left: Set<String> = emptySet(),
    /** I5 tripped: number of rows held for confirmation and their total audio. */
    val bulkHeld: Int = 0,
    val bulkDurationMs: Long = 0,
) {
    val unstable: Int get() = left.size
}

/** An automatically queued recording, as far as [ArrivalCap] is concerned. */
data class Arrival(val mediaUri: String, val sourceId: Long?, val durationMs: Long)

/**
 * The detector's decision pipeline (V3_PLAUD_PLAN.md §3.3, §4.3). Every Android dependency is behind [Port] and
 * [Probe], so the billing invariants are unit-tested: I2 (blocked files: no row, no hash, no ledger), pre-hash
 * location match (MediaStore/SAF double ingest), `scan_ledger` (no re-hash) and I5 (bulk cap).
 */
class IngestEngine(
    private val port: Port,
    private val probe: Probe,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    interface Port {
        suspend fun migrated(): Boolean
        suspend fun sources(): List<WatchSourceEntity>
        suspend fun settings(): AppSettings
        suspend fun findByUri(uri: String): RecordingEntity?
        suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long): RecordingEntity?
        suspend fun findBySha(sha: String): RecordingEntity?
        suspend fun ledger(uri: String): ScanLedgerEntity?
        suspend fun putLedger(e: ScanLedgerEntity)
        /** In the state it is to have: a process that ends right after it leaves nothing half done. */
        suspend fun insert(e: RecordingEntity): Long
        /** What was queued automatically and found after [sinceMs]. */
        suspend fun arrivals(sinceMs: Long): List<Arrival>
        /** Whether a file that could not be read at [lastReadMs] is worth another try. */
        fun readAgain(uri: String, lastReadMs: Long): Boolean = true
        /** A new row; its file was finished at [fileMs]. */
        fun found(id: Long, fileMs: Long) {}
    }

    interface Probe {
        /** URIs whose size did not change between two samples. */
        suspend fun stable(sizes: Map<String, Long>): Set<String>
        fun durationMs(uri: String): Long
        /** Container creation time (METADATA_KEY_DATE), null when unknown. */
        fun mediaTimeMs(uri: String): Long?
        /** SHA-256 of the content, null when unreadable. */
        fun hash(uri: String): String?
        /** Null when it cannot be measured. Asked for short recordings only. */
        suspend fun silent(uri: String, durationMs: Long): Boolean? = null
    }

    private class Ready(val c: IngestCandidate, val source: WatchSourceEntity, val nameTimeMs: Long?)
    private class Planned(val row: RecordingEntity, val action: Action, val fileMs: Long)
    private enum class Action { QUEUE, HOLD, SKIP }

    suspend fun run(raw: List<IngestCandidate>, nowMs: Long = System.currentTimeMillis()): IngestResult {
        if (!port.migrated()) return IngestResult() // closed until the folder migration finished (§3.5)
        val s = port.settings()
        if (!s.consentGiven) return IngestResult()
        var blocked = 0
        val ready = mutableListOf<Ready>()
        val seen = mutableSetOf<String>()
        val left = mutableSetOf<String>()
        var sources = port.sources()
        for (c0 in raw) {
            val c = if (c0.fromSaf) c0 else c0.copy(uri = MediaUris.canonical(c0.uri))
            if (!seen.add(c.uri)) continue
            if (port.findByUri(c.uri) != null) continue
            val source = governing(sources, c)
            val parsed = RecorderFilenameParser.parse(c.displayName, c.relativePath)
            val nameTime = parsed.recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli()
            // ① before stability wait and hashing: blocked files leave no trace (I2).
            if (IngestGate.evaluate(times(c, nameTime, null), source, s.installTimestampMs, true) is IngestGate.Verdict.Block) {
                blocked++
                continue
            }
            if (c.isPending || c.sizeBytes <= 0) { left += c.uri; continue }
            if (c.relativePath != null) {
                val vol = c.volume ?: SourceRules.PRIMARY
                if (port.findByLocation(vol, c.relativePath, c.displayName, c.sizeBytes) != null) continue
            }
            // Evaluated before and unchanged (same size and modified time): no re-hash.
            val l = port.ledger(c.uri)
            if (l != null && l.sizeBytes == c.sizeBytes && l.modifiedMs == (c.modifiedMs ?: 0L)) {
                if (l.verdict != ScanLedgerEntity.VERDICT_UNREADABLE) continue
                if (!port.readAgain(c.uri, l.seenAtMs)) { left += c.uri; continue }
            }
            ready += Ready(c, source!!, nameTime)
        }
        if (ready.isEmpty()) return IngestResult(blocked = blocked, left = left)
        val stable = probe.stable(ready.associate { it.c.uri to it.c.sizeBytes })

        sources = port.sources() // ② with the latest folder settings
        val planned = mutableListOf<Planned>()
        // The same audio found twice in one scan (MediaStore URI + SAF document URI of the same file, or a copy):
        // only the first is planned; the rest are ledgered as duplicates (never two paid transcriptions).
        val plannedShas = mutableSetOf<String>()
        for (r in ready) {
            val c = r.c
            if (c.uri !in stable) { left += c.uri; continue }
            val duration = if (c.durationMs > 0) c.durationMs else probe.durationMs(c.uri)
            if (duration <= 0) { left += c.uri; continue } // not readable yet
            val sha = probe.hash(c.uri)
            if (sha == null) {
                port.putLedger(ledger(c, null, null, ScanLedgerEntity.VERDICT_UNREADABLE, nowMs))
                left += c.uri
                continue
            }
            val dup = port.findBySha(sha) // same audio already known (copy/rename, tombstones included)
            if (dup != null || sha in plannedShas) {
                port.putLedger(ledger(c, sha, dup?.id, ScanLedgerEntity.VERDICT_DUPLICATE, nowMs))
                continue
            }
            val source = governing(sources, c)
            val verdict = IngestGate.evaluate(times(c, r.nameTimeMs, probe.mediaTimeMs(c.uri)), source, s.installTimestampMs, true)
            if (verdict !is IngestGate.Verdict.Admit) {
                blocked++
                continue
            }
            plannedShas += sha
            var p = plan(c, source!!, verdict, duration, sha, s, nowMs)
            if (p.action == Action.QUEUE && duration < SilenceCheck.BELOW_MS && probe.silent(c.uri, duration) == true) {
                p = Planned(p.row.copy(stateReason = SilenceCheck.REASON), Action.SKIP, p.fileMs)
            }
            planned += p
        }

        // The queue follows the ids: the oldest recording first.
        planned.sortBy { it.row.recordedAtMs ?: it.row.contentTimeMs ?: 0L }
        // I5: what arrives within a day is queued up to the cap, the rest waits for the user. What was approved in the
        // past-cut-off sheet is outside of it, on both sides.
        val before = if (planned.none { it.action == Action.QUEUE }) emptyList()
            else port.arrivals(nowMs - ArrivalCap.WINDOW_MS).filterNot { approved(sources, it.sourceId, it.mediaUri) }
        var arrived = before.size
        var arrivedMs = before.sumOf { it.durationMs }
        var full = false
        var queued = 0
        var held = 0
        var skipped = 0
        var bulkHeld = 0
        var bulkMs = 0L
        for (p in planned) {
            val counts = p.action == Action.QUEUE && !approved(sources, p.row.sourceId, p.row.mediaUri)
            if (counts && ArrivalCap.exceeded(arrived + 1, arrivedMs + p.row.durationMs)) full = true
            val isBulk = counts && full
            val row = when {
                isBulk -> p.row.copy(autoEligible = false, stateReason = ArrivalCap.REASON)
                p.action == Action.QUEUE -> p.row.copy(state = RecordingState.QUEUED)
                p.action == Action.SKIP -> p.row.copy(state = RecordingState.SKIPPED)
                else -> p.row
            }
            val id = port.insert(row)
            if (id <= 0) continue // refused by the DB (same mediaUri or same audio SHA, see DbGuards)
            port.found(id, p.fileMs)
            if (counts && !isBulk) { arrived++; arrivedMs += row.durationMs }
            when {
                isBulk -> { bulkHeld++; bulkMs += row.durationMs }
                p.action == Action.QUEUE -> queued++
                p.action == Action.SKIP -> skipped++
                else -> held++
            }
        }
        return IngestResult(queued, held, skipped, blocked, left, bulkHeld, bulkMs)
    }

    private fun governing(sources: List<WatchSourceEntity>, c: IngestCandidate): WatchSourceEntity? =
        if (!c.fromSaf) SourceRules.governingMediaStore(sources, c.relativePath, c.volume)
        else SourceRules.governingMediaStore(sources, c.relativePath, c.volume) ?: SourceRules.governingSaf(sources, c.uri)

    private fun times(c: IngestCandidate, nameTime: Long?, mediaTime: Long?) =
        IngestGate.FileTimes(dateAddedMs = c.dateAddedMs, modifiedMs = c.modifiedMs, nameTimeMs = nameTime, mediaTimeMs = mediaTime)

    private fun ledger(c: IngestCandidate, sha: String?, recId: Long?, verdict: String, now: Long) = ScanLedgerEntity(
        uri = c.uri, sizeBytes = c.sizeBytes, modifiedMs = c.modifiedMs ?: 0L, sha256 = sha, recordingId = recId,
        verdict = verdict, seenAtMs = now,
    )

    private fun plan(
        c: IngestCandidate, source: WatchSourceEntity, v: IngestGate.Verdict.Admit, duration: Long, sha: String,
        s: AppSettings, nowMs: Long,
    ): Planned {
        val parsed = RecorderFilenameParser.parse(c.displayName, c.relativePath)
        val approvedHere = c.uri in approvedUris(source)
        val listOnly = approvedHere && source.approvedListOnly
        val unapprovedBackfill = isBackfill(source, v.contentTimeMs) && (!approvedHere || source.approvedListOnly)
        val (action, reason) = when {
            duration < s.minDurationSec * 1000L -> Action.SKIP to "${s.minDurationSec}초 미만 녹음이라 자동 처리에서 제외했습니다"
            listOnly -> Action.HOLD to LIST_ONLY_REASON
            // A past file the confirmation sheet did not show (e.g. found later by the auxiliary SAF walk) or a
            // "목록에만 넣기" source: never auto-transcribed.
            unapprovedBackfill -> Action.HOLD to if (source.approvedListOnly) LIST_ONLY_REASON else UNAPPROVED_BACKFILL_REASON
            !v.auto -> Action.HOLD to AUTO_OFF_REASON
            parsed.source == RecordingSource.CALL && !s.autoCall -> Action.SKIP to "통화 녹음 자동 처리가 꺼져 있습니다"
            parsed.source == RecordingSource.VOICE && !s.autoVoice -> Action.SKIP to "음성 녹음 자동 처리가 꺼져 있습니다"
            else -> Action.QUEUE to null
        }
        val row = RecordingEntity(
            mediaUri = c.uri,
            displayName = c.displayName,
            relativePath = c.relativePath,
            mimeType = c.mimeType ?: "audio/mp4",
            source = parsed.source,
            sizeBytes = c.sizeBytes,
            durationMs = duration,
            dateAddedSec = (c.dateAddedMs ?: c.modifiedMs ?: nowMs) / 1000,
            audioSha256 = sha,
            counterpart = parsed.counterpart,
            recordedAtMs = parsed.recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli() ?: v.contentTimeMs,
            state = RecordingState.DETECTED,
            stateReason = reason,
            autoEligible = action != Action.HOLD,
            sourceId = source.id,
            // §6.8: the folder's default collection (a collection deleted meanwhile is cleared from the source too).
            collectionId = source.defaultCollectionId,
            contentTimeMs = v.contentTimeMs,
            volume = c.volume,
        )
        return Planned(row, action, fileMs = c.modifiedMs ?: c.dateAddedMs ?: nowMs)
    }

    private fun approved(sources: List<WatchSourceEntity>, sourceId: Long?, uri: String): Boolean {
        val src = sources.firstOrNull { it.id == sourceId } ?: return false
        return uri in approvedUris(src)
    }

    companion object {
        const val AUTO_OFF_REASON = "자동 처리가 꺼진 폴더 · 직접 선택하면 처리합니다"
        const val LIST_ONLY_REASON = "목록에만 넣은 소급분 · 직접 선택하면 처리합니다"
        const val UNAPPROVED_BACKFILL_REASON = "확인하지 않은 과거 녹음 · 직접 선택하면 처리합니다"

        /**
         * A file that already existed when the past cut-off was confirmed (content time before the confirmation):
         * it is auto-processed only when it is in the approved list the user saw (§4.5, I4).
         */
        fun isBackfill(source: WatchSourceEntity, contentTimeMs: Long): Boolean {
            val confirmedAt = source.cutoffConfirmedAtMs ?: return false
            return Math.floorDiv(contentTimeMs, 1000L) < Math.floorDiv(confirmedAt, 1000L)
        }
        private val listSer = ListSerializer(String.serializer())

        fun approvedUris(source: WatchSourceEntity): Set<String> =
            source.approvedUrisJson?.let { runCatching { Json.decodeFromString(listSer, it).toSet() }.getOrNull() }.orEmpty()

        fun encodeApproved(uris: Collection<String>): String = Json.encodeToString(listSer, uris.distinct())
    }
}

/**
 * I5 for new recordings: in any [WINDOW_MS] at most [MAX_FILES] files and [MAX_TOTAL_MS] of audio are queued automatically.
 * Stops the bill of a phone that was moved or of files copied in bulk; the monthly budget is the usual limit.
 */
object ArrivalCap {
    const val WINDOW_MS = 24 * 3_600_000L
    const val MAX_FILES = 50
    const val MAX_TOTAL_MS = 24 * 3_600_000L
    const val REASON = "한꺼번에 감지된 새 녹음 · 확인 후 처리"

    fun exceeded(count: Int, totalMs: Long): Boolean = count > MAX_FILES || totalMs > MAX_TOTAL_MS
}

/** I5 for recordings picked from the index of the device: above this the sheet asks for one more tick. */
object BulkCap {
    const val MAX_FILES = 10
    const val MAX_TOTAL_MS = 3 * 3_600_000L

    fun exceeded(count: Int, totalMs: Long): Boolean = count > MAX_FILES || totalMs > MAX_TOTAL_MS
}

/** Past cut-off preview (§4.5): MediaStore rows plus SAF-only files of the same folder, one entry per file. */
object IngestPreview {
    /** SAF files whose location (volume, folder, name, size) matches a MediaStore row are the same file. */
    fun merge(mediaStore: List<IngestCandidate>, saf: List<IngestCandidate>): List<IngestCandidate> {
        fun key(c: IngestCandidate) = c.relativePath?.let { listOf(c.volume ?: SourceRules.PRIMARY, io.github.stopthinkingman.kirok.data.folders.FolderRules.normalize(it).lowercase(), c.displayName, c.sizeBytes.toString()) }
        val known = mediaStore.mapNotNull(::key).toSet()
        return mediaStore + saf.filter { s -> key(s)?.let { it !in known } ?: true }
    }
}
