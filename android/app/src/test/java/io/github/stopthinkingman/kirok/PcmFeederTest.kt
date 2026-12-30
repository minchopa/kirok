package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.recorder.PcmFeeder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PcmFeederTest {
    private var now = 0L

    /** An encoder with [capacity] bytes to a buffer. Each try takes 10 ms; it is full until [free] says otherwise. */
    private inner class Fake(var capacity: Int = 1000, var free: (tries: Int) -> Boolean = { true }) : PcmFeeder.Encoder {
        val got = ByteArrayOutputStream()
        val pts = mutableListOf<Long>()
        var tries = 0
        var drains = 0
        var ended = false
        override fun offer(pcm: ByteArray, off: Int, len: Int, ptsUs: Long): Int {
            now += 10
            if (!free(tries++)) return 0
            val n = minOf(len, capacity)
            got.write(pcm, off, n)
            pts += ptsUs
            return n
        }
        override fun offerEnd(ptsUs: Long): Boolean {
            now += 10
            if (!free(tries++)) return false
            ended = true
            return true
        }
        override fun drain() { drains++ }
    }

    private fun pcm(n: Int) = ByteArray(n) { (it % 127).toByte() }

    @Test fun piecesGoInWholeAndInOrder() {
        val feeder = PcmFeeder { now }
        val e = Fake(capacity = 1000)
        feeder.feed(e, pcm(4096), 4096)
        assertArrayEquals(pcm(4096), e.got.toByteArray())
        assertEquals(2048L to 0L, feeder.encodedSamples to feeder.droppedSamples)
        assertEquals(listOf(0L, 500 * 1_000_000L / 48_000), e.pts.take(2))
        assertEquals(0, e.drains)
    }

    @Test fun aFullEncoderIsDrainedAndAskedAgain() {
        val feeder = PcmFeeder { now }
        // Full for the first 200 ms: before the fix the sound was dropped after one try.
        val e = Fake(free = { it >= 20 })
        feeder.feed(e, pcm(4096), 4096)
        assertArrayEquals(pcm(4096), e.got.toByteArray())
        assertEquals(20, e.drains)
        assertEquals(0L, feeder.droppedSamples)
    }

    @Test fun afterTheLimitTheRestIsCountedAndNotWaitedForAgain() {
        val feeder = PcmFeeder { now }
        val e = Fake()
        feeder.feed(e, pcm(2000), 2000)
        e.free = { false }
        e.capacity = 1000
        val before = now
        feeder.feed(e, pcm(4096), 4096)
        assertTrue(now - before in PcmFeeder.WAIT_MS..PcmFeeder.WAIT_MS + 20)
        assertEquals(1000L to 2048L, feeder.encodedSamples to feeder.droppedSamples)
        assertEquals(1000L, feeder.firstGapAt)
        // Still stuck: one try, so that the microphone is read on.
        val again = now
        feeder.feed(e, pcm(4096), 4096)
        assertEquals(10L, now - again)
        assertEquals(4096L, feeder.droppedSamples)
        // Free again: what goes in carries on where the file is, and the wait is the whole one again.
        e.free = { true }
        feeder.feed(e, pcm(2000), 2000)
        assertEquals(2000L, feeder.encodedSamples)
        assertEquals(1000 * 1_000_000L / 48_000, e.pts[e.pts.size - 2])
        val free = e.tries
        e.free = { it >= free + 5 }
        feeder.feed(e, pcm(100), 100)
        assertEquals(4096L, feeder.droppedSamples)
        assertEquals(1000L, feeder.firstGapAt)
    }

    @Test fun aPartlyTakenPieceCountsOnlyTheRest() {
        val feeder = PcmFeeder { now }
        val e = Fake(capacity = 1000, free = { it == 0 })
        feeder.feed(e, pcm(4096), 4096)
        assertEquals(500L to 1548L, feeder.encodedSamples to feeder.droppedSamples)
    }

    @Test fun theEndIsAlsoAskedForAgain() {
        val feeder = PcmFeeder { now }
        val e = Fake(free = { it >= 3 })
        feeder.end(e)
        assertTrue(e.ended)
        assertEquals(3, e.drains)
        val never = Fake(free = { false })
        val before = now
        feeder.end(never)
        assertFalse(never.ended)
        assertTrue(now - before <= PcmFeeder.END_WAIT_MS + 20)
    }
}
