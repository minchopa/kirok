package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.recorder.WakeKeeper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeKeeperTest {
    private var now = 1_000L
    private var expires = 0L
    private var taken = 0
    private var released = 0
    private val keeper = WakeKeeper({ expires = now + it; taken++ }, { expires = 0; released++ }, { now })

    @Test
    fun aRecordingOfADayNeverLosesTheLock() {
        keeper.start()
        // The loop comes by every two seconds.
        while (now < 24 * 60 * 60 * 1000L) {
            now += 2_000
            assertTrue("expired at $now", expires > now)
            keeper.keep()
        }
        assertTrue("taken now and then, not every time", taken in 100..200)
    }

    @Test
    fun nothingIsTakenAgainAfterTheEnd() {
        keeper.keep()
        assertEquals("not before the start", 0, taken)
        keeper.start()
        now += WakeKeeper.RENEW_MS - 1
        keeper.keep()
        assertEquals(1, taken)
        keeper.stop()
        keeper.stop()
        now += WakeKeeper.RENEW_MS
        keeper.keep() // the loop's last round
        assertEquals(1 to 1, taken to released)
        assertEquals(0L, expires)
    }
}
