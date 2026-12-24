package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.BudgetLedger
import io.github.stopthinkingman.kirok.data.budget.LedgerStore
import io.github.stopthinkingman.kirok.data.db.CostLedgerEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetLedgerTest {
    internal class FakeStore : LedgerStore {
        val rows = mutableListOf<CostLedgerEntity>()
        private var nextId = 1L
        override suspend fun totalForMonth(monthKey: String) = rows.filter { it.monthKey == monthKey }.sumOf { it.costMicros }
        override suspend fun openReservation(recordingId: Long) =
            rows.filter { it.recordingId == recordingId && it.interactionId == null }.minByOrNull { it.id }
        override suspend fun byInteraction(interactionId: String) = rows.firstOrNull { it.interactionId == interactionId }
        override suspend fun chargedFor(recordingId: Long) = rows.filter { it.recordingId == recordingId && it.interactionId != null }.sumOf { it.costMicros }
        override suspend fun insert(entry: CostLedgerEntity): Long = nextId++.also { rows += entry.copy(id = it) }
        override suspend fun attachInteraction(entryId: Long, interactionId: String) {
            val i = rows.indexOfFirst { it.id == entryId }
            rows[i] = rows[i].copy(interactionId = interactionId)
        }
        override suspend fun updateCost(entryId: Long, costMicros: Long) {
            val i = rows.indexOfFirst { it.id == entryId }
            rows[i] = rows[i].copy(costMicros = costMicros)
        }
        override suspend fun delete(entryId: Long) { rows.removeAll { it.id == entryId } }
    }

    private val now = 1_765_000_000_000L // Dec 2025
    private val tenMin = 10 * 60_000L
    private val guard = BudgetGuard()
    private val est = guard.estimateMicros(tenMin) // 32_000

    @Test
    fun serialReservationsStopAtTheCap() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        val budget = est * 2 + est / 2 // room for exactly two
        // Three recordings queued at once: processed serially, each books before the next is checked.
        val decisions = (1L..3L).map { ledger.reserve(it, tenMin, budget, now) }
        assertTrue(decisions[0] is BudgetDecision.Allowed)
        assertTrue(decisions[1] is BudgetDecision.Allowed)
        assertTrue(decisions[2] is BudgetDecision.Exceeded)
        assertEquals(est * 2, store.totalForMonth(BudgetGuard.monthKey(now)))
        assertTrue(store.totalForMonth(BudgetGuard.monthKey(now)) <= budget)
    }

    @Test
    fun retryReusesReservationAndNeverBlocksItself() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        val budget = est // exactly one recording fits
        assertTrue(ledger.reserve(1, tenMin, budget, now) is BudgetDecision.Allowed)
        // crash/retry before an interaction existed: same recording re-checks — no double booking, no self-block
        assertTrue(ledger.reserve(1, tenMin, budget, now) is BudgetDecision.Allowed)
        assertTrue(ledger.reserve(1, tenMin, budget, now) is BudgetDecision.Allowed)
        assertEquals(1, store.rows.size)
        assertEquals(est, store.totalForMonth(BudgetGuard.monthKey(now)))
    }

    @Test
    fun confirmAttachesOnceAndIsIdempotent() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        ledger.reserve(1, tenMin, 10 * est, now)
        ledger.confirm(1, "int-1", tenMin, est, now)
        ledger.confirm(1, "int-1", tenMin, est, now) // retry / resume backfill
        assertEquals(1, store.rows.size)
        assertEquals("int-1", store.rows.single().interactionId)
    }

    @Test
    fun crashBetweenInteractionAndPersistStillBookedOnce() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        ledger.reserve(1, tenMin, 10 * est, now)
        // interaction "int-lost" was created but the process died before it was persisted;
        // the next run reuses the open reservation and attaches the new interaction.
        ledger.reserve(1, tenMin, 10 * est, now)
        ledger.confirm(1, "int-2", tenMin, est, now)
        assertEquals(1, store.rows.size)
        assertEquals(est, store.totalForMonth(BudgetGuard.monthKey(now)))
    }

    @Test
    fun resumeBackfillWithoutReservationInsertsOnce() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        ledger.confirm(7, "int-old", tenMin, est, now)
        ledger.confirm(7, "int-old", tenMin, est, now)
        assertEquals(1, store.rows.size)
    }

    @Test
    fun releaseAndExceededFreeTheReservation() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        ledger.reserve(1, tenMin, 10 * est, now)
        ledger.release(1)
        assertEquals(0, store.rows.size)
        // a confirmed (billed) interaction is never released
        ledger.reserve(2, tenMin, 10 * est, now)
        ledger.confirm(2, "int-2", tenMin, est, now)
        ledger.release(2)
        assertEquals(1, store.rows.size)
        // re-transcription of the same recording later is a new, separately charged cycle
        assertTrue(ledger.reserve(2, tenMin, 10 * est, now) is BudgetDecision.Allowed)
        assertEquals(2, store.rows.size)
    }

    @Test
    fun staleReservationFromLastMonthIsRebooked() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        val lastMonth = now - 40L * 24 * 3600 * 1000
        ledger.reserve(1, tenMin, 10 * est, lastMonth)
        ledger.reserve(1, tenMin, 10 * est, now)
        assertEquals(1, store.rows.size)
        assertEquals(BudgetGuard.monthKey(now), store.rows.single().monthKey)
    }

    @Test fun oneOfSeveralRequestsTakesOnlyItsShare() = runBlocking {
        val store = FakeStore()
        val ledger = BudgetLedger(store)
        ledger.reserve(1, tenMin, Long.MAX_VALUE, now)
        repeat(2) { ledger.take(1, "a", tenMin / 5, est / 5, now) } // the second time nothing happens
        assertEquals("the rest stays booked", est - est / 5, store.openReservation(1)!!.costMicros)
        assertEquals(est, store.totalForMonth(BudgetGuard.monthKey(now)))
        ledger.take(1, "b", tenMin, est - est / 5, now)
        assertEquals("nothing left to hold", null, store.openReservation(1))
        assertEquals(listOf("a", "b"), store.rows.map { it.interactionId })
        assertEquals(est, ledger.chargedFor(1))
    }
}
