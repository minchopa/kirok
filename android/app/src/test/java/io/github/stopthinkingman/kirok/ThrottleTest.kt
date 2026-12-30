package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.util.Throttle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThrottleTest {
    private var now = 0L

    @Test fun theTrashSweepRunsOnceADay() {
        val day = 86_400_000L
        val sweep = Throttle(day) { now }
        assertFalse("the start of the process has just done it", sweep.due())
        now = day - 1
        assertFalse(sweep.due())
        now = day
        assertTrue(sweep.due())
        assertFalse(sweep.due())
        now = 2 * day
        assertTrue(sweep.due())
    }
}
