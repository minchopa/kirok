package io.github.stopthinkingman.kirok.data.repo

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState

/** Storage the delete flow needs (Room in the app, an in-memory fake in tests). */
interface TombstoneStore {
    suspend fun <T> tx(block: suspend () -> T): T
    /** Unfiltered lookup (tombstones included). */
    suspend fun getRaw(id: Long): RecordingEntity?
    suspend fun hasActiveUri(uri: String): Boolean
    suspend fun put(e: RecordingEntity)
    suspend fun tombstones(): List<RecordingEntity>
    /** Every [io.github.stopthinkingman.kirok.data.db.TombstoneTables.PURGED] table + cross-recording Ask messages. */
    suspend fun deleteChildren(recordingId: Long)
    /** Gives back an open (not yet confirmed) budget reservation; no-op when there is none. */
    suspend fun releaseBudget(recordingId: Long)
}

internal suspend fun TombstoneStore.claimUpload(
    id: Long, ledger: BudgetLedger, limit: Long, now: Long, microsPerMinute: Long = io.github.stopthinkingman.kirok.data.budget.BudgetGuard.DEFAULT_MICROS_PER_MINUTE,
    /** Null: all of it. */
    audioMs: Long? = null, reason: String? = null,
): BudgetDecision? = tx {
    val row = getRaw(id) ?: return@tx null
    if (row.deletedAtMs != null || row.interactionId != null || row.transcriptText != null ||
        row.state !in setOf(RecordingState.QUEUED, RecordingState.RETRYING, RecordingState.UPLOADING)
    ) return@tx null
    val decision = ledger.reserve(id, audioMs ?: row.durationMs, limit, now, microsPerMinute)
    if (decision is BudgetDecision.Allowed) {
        put(row.copy(state = RecordingState.UPLOADING, stateReason = reason, updatedAtMs = now))
    }
    decision
}

/**
 * One request of a recording is about to leave: the row names it and its charge is booked, in one step. False: the row was
 * deleted or taken over since [claimUpload].
 */
internal suspend fun TombstoneStore.bookRequest(
    id: Long, ledger: BudgetLedger, ref: String, audioMs: Long, costMicros: Long, reason: String?, now: Long,
): Boolean = tx {
    val row = getRaw(id) ?: return@tx false
    if (row.deletedAtMs != null || row.interactionId != null || row.state != RecordingState.UPLOADING) return@tx false
    ledger.take(id, ref, audioMs, costMicros, now)
    put(row.copy(state = RecordingState.TRANSCRIBING, stateReason = reason, interactionId = ref, costMicros = ledger.chargedFor(id), updatedAtMs = now))
    true
}

/**
 * That request is over, or was cut off: the row is as before it, and the charge stands at [costMicros] or, without
 * [charge], is taken back. Between two requests the row is UPLOADING; TRANSCRIBING without a reference would read as a lost
 * answer. The state is written directly, as there is no such step in the workflow. Safe to repeat.
 *
 * [done]: its piece is finished, so the tries that cost nothing (429, no connection) start anew for the next one. A piece is
 * finished only once, which is what bounds them.
 */
internal suspend fun TombstoneStore.closeRequest(
    id: Long, ledger: BudgetLedger, ref: String, audioMs: Long, costMicros: Long, charge: Boolean, now: Long,
    done: Boolean = false,
) = tx {
    if (charge) {
        ledger.take(id, ref, audioMs, costMicros, now)
        ledger.adjust(ref, costMicros)
    } else ledger.refund(ref)
    val row = getRaw(id)
    if (row?.interactionId == ref) {
        put(row.copy(state = RecordingState.UPLOADING, interactionId = null, costMicros = ledger.chargedFor(id), updatedAtMs = now,
            attempts = if (done) 0 else row.attempts))
    }
}

/**
 * A run refused by "Wi‑Fi에서만" goes back to waiting in one step with its budget: the open reservation (or the charge of
 * a request that was never sent) is given back, and the next run books it again. Null: not ours to change any more.
 */
internal suspend fun TombstoneStore.holdForWifi(id: Long, ledger: BudgetLedger, now: Long): RecordingEntity? = tx {
    val row = getRaw(id) ?: return@tx null
    val held = io.github.stopthinkingman.kirok.worker.TranscribeQueue.heldForWifi(row, now) ?: return@tx null
    put(held)
    if (held.interactionId == null) {
        row.interactionId?.let { ledger.refund(it) }
        ledger.release(id)
    }
    held
}

/** At the start of the app: [drop] for each of [ids] whose recording has no use for them any more. */
internal suspend fun sweepSends(ids: Set<Long>, row: suspend (Long) -> RecordingEntity?, drop: (Long) -> Unit) {
    for (id in ids) if (RecordingDeleter.needsNoSends(row(id))) drop(id)
}

data class SoftDeleteResult(val deleted: List<Long>, val blockedInProgress: List<Long>)

/**
 * In-place tombstone deletion (V2_UX_PLAN §4.3). The row is never removed: its unique `mediaUri` and
 * `audioSha256` keep the detector from treating the audio as new (which would bill it again).
 *
 *  1. [softDelete] – `deletedAtMs = now` (hidden everywhere, undoable for a few seconds)
 *  2. [purge]      – contents wiped in one transaction, state forced to SKIPPED / not auto-eligible
 *
 * [undo] reverses step 1 before the purge, [revive] brings a purged tombstone back as an unprocessed
 * ("미처리") item that is only transcribed when the user explicitly asks.
 */
class RecordingDeleter(
    private val store: TombstoneStore,
    /** Gets the job reference of each row whose contents were wiped, after the transaction (on-device checkpoint files). */
    private val dropJob: (String) -> Unit = {},
    /** Gets the id of each such row: what it has sent, and the pieces it was cut into. */
    private val dropFiles: (Long) -> Unit = {},
    /** Whether a hidden row was deleted on the web, asked in the transaction that would wipe it. */
    private val web: (RecordingEntity) -> Web = { Web.NO },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Deleted on the web: [KEPT] for 30 days, then [EXPIRED]. [NO]: deleted on the phone. */
    enum class Web { NO, KEPT, EXPIRED }

    suspend fun softDelete(ids: Collection<Long>): SoftDeleteResult = store.tx {
        val deleted = mutableListOf<Long>()
        val blocked = mutableListOf<Long>()
        val now = clock()
        for (id in ids.distinct()) {
            val cur = store.getRaw(id) ?: continue
            if (cur.deletedAtMs != null) continue
            // Checked inside the transaction (never from the UI's possibly stale copy).
            if (!canDelete(cur)) { blocked += id; continue }
            // A queued item may hold a budget reservation that would otherwise stay on the month total.
            if (cur.state in RELEASE_ON_DELETE) store.releaseBudget(id)
            store.put(cur.copy(deletedAtMs = now, updatedAtMs = now))
            deleted += id
        }
        SoftDeleteResult(deleted, blocked)
    }

    /** Undo within the snackbar window: only rows that were not purged yet come back unchanged. */
    suspend fun undo(ids: Collection<Long>): List<RecordingEntity> = store.tx {
        ids.mapNotNull { id ->
            val cur = store.getRaw(id) ?: return@mapNotNull null
            if (cur.deletedAtMs == null || isPurged(cur)) return@mapNotNull null
            cur.copy(deletedAtMs = null, updatedAtMs = clock()).also { store.put(it) }
        }
    }

    /**
     * Wipes the contents of soft-deleted rows. Returns the purged rows (to release URI grants, notifications). What the web
     * deleted stays for its 30 days unless the user wants it gone [now].
     */
    suspend fun purge(ids: Collection<Long>, now: Boolean = false): List<RecordingEntity> = wiping { jobs ->
        ids.mapNotNull { id ->
            val cur = store.getRaw(id) ?: return@mapNotNull null
            if (cur.deletedAtMs == null || isPurged(cur)) return@mapNotNull null
            if (!now && web(cur) == Web.KEPT) return@mapNotNull null
            cur.interactionId?.let { jobs += it }
            store.deleteChildren(id)
            // Unconditional: a worker may have reserved budget between our state check and the hide.
            store.releaseBudget(id)
            purged(cur, clock()).also { store.put(it) }
        }
    }

    /** The wipe clears `interactionId`, so the references are collected first and dropped once it is committed. */
    private suspend fun wiping(block: suspend (MutableList<String>) -> List<RecordingEntity>): List<RecordingEntity> {
        val jobs = mutableListOf<String>()
        val rows = store.tx { block(jobs) }
        jobs.forEach { runCatching { dropJob(it) } }
        rows.forEach { runCatching { dropFiles(it.id) } }
        return rows
    }

    suspend fun releaseIfUnused(uri: String, release: () -> Unit) = store.tx {
        if (!store.hasActiveUri(uri)) release()
    }

    /** Leftovers from an earlier session (app killed during the undo window), and what the web deleted 30 days ago. */
    suspend fun purgePending(): List<RecordingEntity> =
        purge(store.tombstones().filter { !isPurged(it) }.map { it.id })

    /**
     * "삭제한 녹음 다시 표시": the row stays (deleting it would make the next scan re-queue and bill it);
     * it reappears as SKIPPED + not auto-eligible, i.e. under "미처리" with a manual "처리하기".
     */
    suspend fun revive(ids: Collection<Long>): List<RecordingEntity> = wiping { jobs ->
        ids.mapNotNull { id ->
            val cur = store.getRaw(id) ?: return@mapNotNull null
            if (cur.deletedAtMs == null) return@mapNotNull null
            if (!isPurged(cur) && web(cur) != Web.NO) {
                // Its contents are still here: back as it was.
                return@mapNotNull cur.copy(deletedAtMs = null, updatedAtMs = clock()).also { store.put(it) }
            }
            val base = if (isPurged(cur)) cur else { cur.interactionId?.let { jobs += it }; store.deleteChildren(id); purged(cur, clock()) }
            base.copy(deletedAtMs = null, stateReason = REVIVED_REASON, updatedAtMs = clock()).also { store.put(it) }
        }
    }

    suspend fun reviveAll(): List<RecordingEntity> = revive(store.tombstones().map { it.id })

    companion object {
        const val PURGED_REASON = "삭제됨"
        const val REVIVED_REASON = "삭제했던 녹음 · 직접 선택하면 처리합니다"

        /** Already billed or held by a running worker. */
        val IN_PROGRESS = setOf(RecordingState.UPLOADING, RecordingState.TRANSCRIBING, RecordingState.SUMMARIZING)
        val RELEASE_ON_DELETE = setOf(RecordingState.QUEUED, RecordingState.RETRYING)

        fun canDelete(r: RecordingEntity): Boolean = r.state !in IN_PROGRESS

        fun isPurged(r: RecordingEntity): Boolean =
            r.deletedAtMs != null && r.state == RecordingState.SKIPPED && r.stateReason == PURGED_REASON

        /**
         * May what was sent of it and the pieces it was cut into go? A deletion wipes the row first, and may be cut off before
         * the files. Not while it can still be undone: the files say what has been paid for.
         */
        fun needsNoSends(r: RecordingEntity?): Boolean =
            r == null || r.transcriptText != null || isPurged(r) || r.state == RecordingState.SKIPPED &&
                (r.stateReason == REVIVED_REASON || r.stateReason == io.github.stopthinkingman.kirok.worker.TranscribeQueue.NO_SPEECH)

        /**
         * Keeps only what de-duplication and bookkeeping need: id, mediaUri, audioSha256, displayName, sizeBytes,
         * durationMs, dateAddedSec, deletedAtMs and remoteFileName (the orphan sweep deletes the Gemini upload and
         * clears it). The state is written directly: DONE → SKIPPED is not a legal workflow transition.
         */
        fun purged(r: RecordingEntity, nowMs: Long): RecordingEntity = r.copy(
            transcriptText = null, transcriptJson = null,
            summaryJson = null, summaryText = null, summaryFirstLine = null,
            title = null, counterpart = null, userNote = null, tags = null,
            interactionId = null, bridgeJobId = null,
            todoCount = 0, starred = false, starredAtMs = null, titleEdited = false,
            searchExtra = null, collectionId = null, transcriptRev = 0, askExcluded = false, contentTimeMs = r.contentTimeMs,
            state = RecordingState.SKIPPED, stateReason = PURGED_REASON, autoEligible = false,
            updatedAtMs = nowMs,
        )
    }
}
