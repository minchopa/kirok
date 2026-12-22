package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.BudgetDecision
import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.Money
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class BudgetGuardTest {
    private val guard = BudgetGuard()

    @Test
    fun estimateIsPerMinuteRoundedUp() {
        assertEquals(3_200, guard.estimateMicros(60_000))       // 1 min = $0.0032
        assertEquals(192_000, guard.estimateMicros(3_600_000))  // 1 h ≈ $0.19
        assertEquals(54, guard.estimateMicros(1))               // 1 s rounded up
        assertEquals(0, guard.estimateMicros(0))
    }

    @Test
    fun defaultBudgetIsTenDollars() {
        assertEquals(10_000_000, BudgetGuard.DEFAULT_MONTHLY_BUDGET_MICROS)
        assertEquals("$10.00", Money.format(BudgetGuard.DEFAULT_MONTHLY_BUDGET_MICROS))
    }

    @Test
    fun allowsWithinBudget() {
        val d = guard.check(60_000, spentThisMonthMicros = 1_000_000, monthlyBudgetMicros = 10_000_000)
        assertTrue(d is BudgetDecision.Allowed)
        assertEquals(10_000_000 - 1_000_000 - 3_200, (d as BudgetDecision.Allowed).remainingAfterMicros)
    }

    @Test
    fun blocksWhenEstimateWouldExceed() {
        val d = guard.check(60_000, spentThisMonthMicros = 9_998_000, monthlyBudgetMicros = 10_000_000)
        assertTrue(d is BudgetDecision.Exceeded)
        assertTrue((d as BudgetDecision.Exceeded).messageKo.contains("$10.00"))
    }

    @Test
    fun exactBudgetIsAllowed() {
        assertTrue(guard.check(60_000, 10_000_000 - 3_200, 10_000_000) is BudgetDecision.Allowed)
    }

    @Test
    fun monthKey() {
        assertEquals("2026-12", BudgetGuard.monthKey(1_796_100_000_000, ZoneId.of("Asia/Seoul")))
        assertEquals("2026-11", BudgetGuard.monthKey(1_796_000_000_000, ZoneId.of("Asia/Seoul")))
    }

    @Test
    fun cellularLimit() {
        val limit = UploadPolicy.DEFAULT_CELLULAR_LIMIT_BYTES
        assertEquals(20L * 1024 * 1024, limit)
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(limit, route = NetworkRoute.METERED, cellularLimitBytes = limit))
        assertTrue(UploadPolicy.decide(limit + 1, route = NetworkRoute.METERED, cellularLimitBytes = limit) is UploadDecision.WaitForUnmetered)
        assertEquals(UploadDecision.Allowed, UploadPolicy.decide(limit * 10, route = NetworkRoute.WIFI, cellularLimitBytes = limit))
    }
}
