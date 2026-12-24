package io.github.stopthinkingman.kirok.data.budget

import io.github.stopthinkingman.kirok.data.db.CostLedgerEntity

/** Storage seam for [BudgetLedger] (Room in production, an in-memory fake in unit tests). */
interface LedgerStore {
    suspend fun totalForMonth(monthKey: String): Long
    /** The recording's reservation that is not yet tied to an interaction (interactionId IS NULL). */
    suspend fun openReservation(recordingId: Long): CostLedgerEntity?
    suspend fun byInteraction(interactionId: String): CostLedgerEntity?
    /** Everything booked for requests of the recording, without its open reservation. */
    suspend fun chargedFor(recordingId: Long): Long
    suspend fun insert(entry: CostLedgerEntity): Long
    suspend fun attachInteraction(entryId: Long, interactionId: String)
    suspend fun updateCost(entryId: Long, costMicros: Long)
    suspend fun delete(entryId: Long)
}

/**
 * Budget accounting with reservations, so the monthly cap holds across retries, crashes and
 * concurrent callers. Every method is expected to run inside one DB transaction.
 *
 * Lifecycle of one transcription cycle of a recording:
 *  1. [reserve] — budget check and estimate booked atomically, before any upload. A retry reuses the
 *     same open reservation (it is excluded from "spent" so a recording never blocks itself).
 *  2. [confirm] — the interaction id is attached as soon as it exists. Idempotent per interaction,
 *     and per recording cycle: at most one ledger row per cycle, even after a crash between
 *     interaction creation and persistence (the open reservation is reused/attached).
 *  3. [release] — terminal failure before any interaction was created: nothing was billed.
 *
 * A later deliberate re-transcription starts a new cycle (the previous row already has an
 * interaction id) and is therefore charged again, which matches what Gemini bills.
 */
class BudgetLedger(private val store: LedgerStore, private val guard: BudgetGuard = BudgetGuard()) {

    suspend fun reserve(recordingId: Long, durationMs: Long, monthlyBudgetMicros: Long, nowMs: Long, microsPerMinute: Long = guard.microsPerMinute): BudgetDecision {
        val rate = BudgetGuard(microsPerMinute)
        val month = BudgetGuard.monthKey(nowMs)
        var open = store.openReservation(recordingId)
        if (open != null && (open.monthKey != month || open.costMicros != rate.estimateMicros(durationMs))) {
            store.delete(open.id) // stale reservation from a previous month: re-book in the current one
            open = null
        }
        val spentExcludingSelf = store.totalForMonth(month) - (open?.costMicros ?: 0)
        val decision = rate.check(durationMs, spentExcludingSelf, monthlyBudgetMicros)
        when (decision) {
            is BudgetDecision.Allowed -> if (open == null) {
                store.insert(
                    CostLedgerEntity(
                        recordingId = recordingId, monthKey = month, audioMs = durationMs,
                        costMicros = decision.estimateMicros, interactionId = null, createdAtMs = nowMs,
                    ),
                )
            }
            is BudgetDecision.Exceeded -> open?.let { store.delete(it.id) }
        }
        return decision
    }

    suspend fun confirm(recordingId: Long, interactionId: String, audioMs: Long, costMicros: Long, nowMs: Long) {
        if (store.byInteraction(interactionId) != null) return
        val open = store.openReservation(recordingId)
        if (open != null) {
            store.attachInteraction(open.id, interactionId)
        } else {
            store.insert(
                CostLedgerEntity(
                    recordingId = recordingId, monthKey = BudgetGuard.monthKey(nowMs), audioMs = audioMs,
                    costMicros = costMicros, interactionId = interactionId, createdAtMs = nowMs,
                ),
            )
        }
    }

    /**
     * Like [confirm] for one of several requests of a recording: its share comes out of the open reservation, which stays
     * for the rest. Every request has a row of its own.
     */
    suspend fun take(recordingId: Long, interactionId: String, audioMs: Long, costMicros: Long, nowMs: Long) {
        if (store.byInteraction(interactionId) != null) return
        store.openReservation(recordingId)?.let { open ->
            store.delete(open.id)
            val rest = open.costMicros - costMicros
            if (rest > 0) store.insert(open.copy(id = 0, audioMs = maxOf(open.audioMs - audioMs, 0), costMicros = rest))
        }
        store.insert(
            CostLedgerEntity(
                recordingId = recordingId, monthKey = BudgetGuard.monthKey(nowMs), audioMs = audioMs,
                costMicros = costMicros, interactionId = interactionId, createdAtMs = nowMs,
            ),
        )
    }

    suspend fun chargedFor(recordingId: Long): Long = store.chargedFor(recordingId)

    suspend fun refund(ref: String) { store.byInteraction(ref)?.let { store.delete(it.id) } }
    suspend fun adjust(ref: String, cost: Long) { store.byInteraction(ref)?.let { store.updateCost(it.id, cost) } }

    suspend fun release(recordingId: Long) {
        store.openReservation(recordingId)?.let { store.delete(it.id) }
    }
}
