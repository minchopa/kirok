package io.github.stopthinkingman.kirok.data.repo

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.budget.LedgerStore
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.db.CostLedgerEntity
import io.github.stopthinkingman.kirok.data.db.HighlightEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.db.Tags
import io.github.stopthinkingman.kirok.data.db.TombstoneTables
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.search.SearchField
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.search.SearchQuery
import io.github.stopthinkingman.kirok.data.model.RecordingStateMachine
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class RecordingRepository(private val db: AppDatabase, dropFiles: (Long) -> Unit = {}, web: (RecordingEntity) -> RecordingDeleter.Web = { RecordingDeleter.Web.NO }, dropJob: (String) -> Unit = {}) {
    private val dao = db.recordings()
    private val index = SearchIndexer(db)

    fun observeList(): Flow<List<RecordingListItem>> = dao.observeList()
    fun observeWifiWaitCount(): Flow<Int> = dao.observeWifiWaitCount()
    fun observe(id: Long): Flow<RecordingEntity?> = dao.observe(id)
    fun search(text: String, field: SearchField = SearchField.ALL): Flow<List<RecordingListItem>> =
        SearchQuery.build(text, field)?.let { b -> dao.searchRaw(SimpleSQLiteQuery(b.sql, b.args.toTypedArray())) } ?: flowOf(emptyList())
    suspend fun get(id: Long) = dao.get(id)
    suspend fun findByUri(uri: String) = dao.findByUri(uri)
    suspend fun findBySha(sha: String) = dao.findBySha(sha)
    suspend fun insert(e: RecordingEntity): Long = dao.insert(e)
    suspend fun inStates(vararg states: RecordingState) = dao.inStates(states.toList())
    suspend fun withRemoteFile() = dao.withRemoteFile()
    suspend fun onDeviceJobRefs(): List<String> = dao.onDeviceJobRefs()
    fun observeTombstoneCount(): Flow<Int> = dao.observeTombstoneCount()
    fun observeAllTags(): Flow<List<String>> = dao.observeAllTags().map { rows ->
        rows.flatMap { Tags.parse(it) }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
    }

    /** Why a queued recording has not started. Nothing else changes, so a retry keeps its time. */
    suspend fun explain(id: Long, state: RecordingState, reason: String?) = db.withTransaction {
        dao.get(id)?.takeIf { it.state == state && it.deletedAtMs == null }?.let { dao.update(it.copy(stateReason = reason)) }
        Unit
    }

    /** Updates fields without changing state. */
    suspend fun update(id: Long, mutate: (RecordingEntity) -> RecordingEntity): RecordingEntity? = db.withTransaction {
        val cur = dao.get(id) ?: return@withTransaction null
        mutate(cur).copy(updatedAtMs = System.currentTimeMillis()).also { dao.update(it) }
    }

    /**
     * Validated state transition. Returns null if the recording is missing or the transition is illegal
     * (e.g. a concurrent worker already moved it), so callers can stop gracefully.
     */
    suspend fun transition(
        id: Long,
        to: RecordingState,
        reason: String? = null,
        workerDeferral: Boolean = false,
        mutate: (RecordingEntity) -> RecordingEntity = { it },
    ): RecordingEntity? = db.withTransaction {
        val cur = dao.get(id) ?: return@withTransaction null
        // Deleted (tombstone): workers stop at their next step instead of resurrecting it.
        if (cur.deletedAtMs != null) return@withTransaction null
        // Only a manual request may requeue a held item. A stale worker cannot
        // restore it via Wi-Fi deferral or start a submission after the hold.
        if (cur.state == RecordingState.NEEDS_ACTION && cur.interactionId == null &&
            (to == RecordingState.TRANSCRIBING || workerDeferral)) return@withTransaction null
        if (cur.state != to && !RecordingStateMachine.canTransition(cur.state, to)) return@withTransaction null
        mutate(cur).copy(state = to, stateReason = reason, updatedAtMs = System.currentTimeMillis())
            .also { dao.update(it) }
    }

    suspend fun holdPendingTranscriptions() = db.withTransaction {
        val now = System.currentTimeMillis()
        for (row in dao.pendingTranscriptions()) {
            dao.update(TranscribeQueue.holdForEngineChange(row, now))
            ledger.release(row.id)
        }
    }

    // ---- Delete (tombstone), see RecordingDeleter
    private val recordingStore = object : TombstoneStore {
        override suspend fun <T> tx(block: suspend () -> T): T = db.withTransaction { block() }
        override suspend fun hasActiveUri(uri: String) = dao.hasActiveUri(uri)
        override suspend fun getRaw(id: Long) = dao.get(id)
        override suspend fun put(e: RecordingEntity) = dao.update(e)
        override suspend fun tombstones() = dao.tombstones()
        override suspend fun deleteChildren(recordingId: Long) {
            // Every child table holding this recording's content (§7.4; list checked by TombstoneTablesTest).
            val w = db.openHelper.writableDatabase
            TombstoneTables.PURGED.forEach { t -> w.execSQL("DELETE FROM `$t` WHERE `recordingId` = ?", arrayOf<Any>(recordingId)) }
            // Cross-recording Ask: drop every answer whose excerpts included this recording, with its question.
            val threads = db.askThreads()
            val answers = threads.messagesUsing(recordingId)
            if (answers.isNotEmpty()) {
                val questions = answers.mapNotNull { a -> threads.message(a)?.let { threads.questionBefore(it.threadId, a) } }
                threads.deleteMessages(answers + questions)
                threads.deleteEmptyThreads()
            }
        }
        override suspend fun releaseBudget(recordingId: Long) = ledger.release(recordingId)
    }
    val deleter = RecordingDeleter(recordingStore, dropJob = dropJob, dropFiles = dropFiles, web = web)

    // ---- Star / note / title / tags
    suspend fun setStarred(ids: Collection<Long>, starred: Boolean, nowMs: Long = System.currentTimeMillis()) = db.withTransaction {
        ids.forEach { id -> update(id) { if (it.deletedAtMs != null) it else it.copy(starred = starred, starredAtMs = if (starred) nowMs else null) } }
    }
    suspend fun setNote(id: Long, note: String) = update(id) { it.copy(userNote = note.trimEnd().ifBlank { null }) }
    suspend fun setTitle(id: Long, title: String) = update(id) {
        val t = title.trim()
        if (t.isEmpty()) it.copy(title = null, titleEdited = false) else it.copy(title = t, titleEdited = true)
    }
    suspend fun setTags(id: Long, tags: List<String>) {
        update(id) { it.copy(tags = Tags.encode(tags)) }
        index.refresh(id)
    }

    // ---- Ask AI history (device only)
    fun observeAsk(id: Long) = db.askMessages().observe(id)
    suspend fun askHistory(id: Long) = db.askMessages().list(id)
    suspend fun addExchange(question: AskMessageEntity, answer: AskMessageEntity) = db.withTransaction {
        require(question.recordingId == answer.recordingId)
        val recording = dao.get(question.recordingId) ?: return@withTransaction
        if (recording.deletedAtMs != null) return@withTransaction
        db.askMessages().insert(question)
        db.askMessages().insert(answer)
    }
    suspend fun clearAsk(id: Long) = db.askMessages().deleteFor(id)

    // ---- Highlights
    fun observeHighlights(id: Long) = db.highlights().observe(id)
    suspend fun toggleHighlight(id: Long, startMs: Long, endMs: Long, text: String, existing: Boolean) {
        if (existing) db.highlights().deleteAt(id, startMs)
        else db.highlights().insert(HighlightEntity(recordingId = id, startMs = startMs, endMs = endMs, text = text))
    }

    // Speakers
    fun observeAliases(id: Long) = db.speakerAliases().observe(id)
    suspend fun aliases(id: Long): Map<String, String> = db.speakerAliases().list(id).associate { it.speaker to it.alias }
    suspend fun setAlias(
        id: Long, speaker: String, alias: String, origin: String = "user", profileId: Long? = null,
    ) = db.withTransaction {
        db.speakerAliases().upsert(SpeakerAliasEntity(id, speaker, alias.trim(), origin, profileId))
        update(id) { it.copy(transcriptRev = it.transcriptRev + 1) }
        index.refresh(id)
        Unit
    }
    suspend fun swapAliases(id: Long, a: String, b: String, defaultA: String, defaultB: String) = db.withTransaction {
        val m = aliases(id)
        val aliasA = m[a]?.takeIf { it.isNotBlank() } ?: defaultA
        val aliasB = m[b]?.takeIf { it.isNotBlank() } ?: defaultB
        setAlias(id, a, aliasB)
        setAlias(id, b, aliasA)
    }

    // Costs
    suspend fun spentThisMonth(nowMs: Long = System.currentTimeMillis()): Long =
        db.costLedger().totalForMonth(BudgetGuard.monthKey(nowMs))
    fun observeSpentThisMonth(nowMs: Long = System.currentTimeMillis()): Flow<Long> =
        db.costLedger().observeTotalForMonth(BudgetGuard.monthKey(nowMs))

    private val ledger = BudgetLedger(object : LedgerStore {
        private val d = db.costLedger()
        override suspend fun totalForMonth(monthKey: String) = d.totalForMonth(monthKey)
        override suspend fun openReservation(recordingId: Long) = d.openReservation(recordingId)
        override suspend fun byInteraction(interactionId: String) = d.byInteraction(interactionId)
        override suspend fun chargedFor(recordingId: Long) = d.chargedFor(recordingId)
        override suspend fun insert(entry: CostLedgerEntity) = d.insert(entry)
        override suspend fun attachInteraction(entryId: Long, interactionId: String) = d.attachInteraction(entryId, interactionId)
        override suspend fun updateCost(entryId: Long, costMicros: Long) = d.updateCost(entryId, costMicros)
        override suspend fun delete(entryId: Long) = d.delete(entryId)
    })

    /** Atomic budget check + reservation (see [BudgetLedger.reserve]). */
    suspend fun claimUpload(id: Long, monthlyBudgetMicros: Long, microsPerMinute: Long = io.github.stopthinkingman.kirok.data.budget.BudgetGuard.DEFAULT_MICROS_PER_MINUTE) =
        recordingStore.claimUpload(id, ledger, monthlyBudgetMicros, System.currentTimeMillis(), microsPerMinute)

    /** The next request of a recording that may need several: [audioMs] is what is left of it. */
    suspend fun claimRest(id: Long, monthlyBudgetMicros: Long, microsPerMinute: Long, audioMs: Long, reason: String?) =
        recordingStore.claimUpload(id, ledger, monthlyBudgetMicros, System.currentTimeMillis(), microsPerMinute, audioMs, reason)

    suspend fun bookRequest(id: Long, ref: String, audioMs: Long, costMicros: Long, reason: String?) =
        recordingStore.bookRequest(id, ledger, ref, audioMs, costMicros, reason, System.currentTimeMillis())

    suspend fun closeRequest(id: Long, ref: String, audioMs: Long, costMicros: Long, charge: Boolean, done: Boolean) =
        recordingStore.closeRequest(id, ledger, ref, audioMs, costMicros, charge, System.currentTimeMillis(), done)

    /** "Wi‑Fi에서만" stopped a running transcription (see [TombstoneStore.holdForWifi]). */
    suspend fun holdForWifi(id: Long) = recordingStore.holdForWifi(id, ledger, System.currentTimeMillis())

    /** Terminal failure before an interaction existed: give the reservation back. */
    suspend fun clearSubmission(id: Long, refund: Boolean) = db.withTransaction {
        val ref = get(id)?.interactionId ?: return@withTransaction
        if (refund) ledger.refund(ref)
        update(id) { it.copy(interactionId = null, costMicros = if (refund) 0 else it.costMicros) }
    }

    suspend fun adjustCharge(id: Long, cost: Long) = db.withTransaction {
        val ref = get(id)?.interactionId ?: return@withTransaction
        ledger.adjust(ref, cost)
        update(id) { it.copy(costMicros = cost) }
    }

    suspend fun releaseBudget(recordingId: Long) = db.withTransaction { ledger.release(recordingId) }

    /**
     * Persists the new interaction id (state TRANSCRIBING) and books its charge in the same transaction,
     * so a crash can never leave an interaction without a ledger row (or vice versa).
     */
    suspend fun markInteractionCreated(
        recordingId: Long,
        interactionId: String,
        audioMs: Long,
        costMicros: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): RecordingEntity? = db.withTransaction {
        val moved = transition(recordingId, RecordingState.TRANSCRIBING, null) {
            it.copy(interactionId = interactionId, costMicros = costMicros,
                remoteFileName = if (interactionId.startsWith("br:")) interactionId else it.remoteFileName)
        }
        if (moved != null) ledger.confirm(recordingId, interactionId, audioMs, costMicros, nowMs)
        moved
    }

    /** Idempotent backfill on resume (no-op when the interaction is already booked). */
    suspend fun confirmCharge(recordingId: Long, interactionId: String, audioMs: Long, costMicros: Long, nowMs: Long = System.currentTimeMillis()) =
        db.withTransaction { ledger.confirm(recordingId, interactionId, audioMs, costMicros, nowMs) }
}
