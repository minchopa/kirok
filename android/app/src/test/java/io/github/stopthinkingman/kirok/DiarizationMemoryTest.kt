package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules.Skip
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** K1: diarization reads one PCM spool into a single array, and skips with a reason instead of running out of heap. */
class DiarizationMemoryTest {
    private val mb = 1024L * 1024
    private val jobId = "0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b"

    @Test fun precheckSeparatesTooLongFromNoMemoryAndDisk() {
        val hour = 3_600_000L
        // 60 min = 230 MB of floats: fits a 512 MB large heap, not a 256 MB one.
        assertNull(DiarizationRules.precheck(hour, 512 * mb, 40 * mb, 10_000 * mb))
        assertEquals(Skip.TOO_LONG, DiarizationRules.precheck(hour, 256 * mb, 40 * mb, 10_000 * mb))
        assertEquals(Skip.NO_MEMORY, DiarizationRules.precheck(hour, 512 * mb, 300 * mb, 10_000 * mb))
        assertEquals(Skip.NO_SPACE, DiarizationRules.precheck(hour, 512 * mb, 40 * mb, 150 * mb))
        // 120 min = 461 MB of floats + headroom exceeds 512 MB.
        assertEquals(Skip.TOO_LONG, DiarizationRules.precheck(2 * hour, 512 * mb, 40 * mb, 10_000 * mb))
        assertNull(DiarizationRules.precheck(0, 1, 1, 1))
        assertTrue(DiarizationRules.waitForCharge(true, 30 * 60_000L, charging = false))
        assertFalse(DiarizationRules.waitForCharge(true, 30 * 60_000L, charging = true))
        assertFalse(DiarizationRules.waitForCharge(true, 29 * 60_000L, charging = false))
        assertFalse(DiarizationRules.waitForCharge(false, hour, charging = false))
        assertEquals(109, DiarizationRules.maxMinutes(512 * mb))
    }

    @Test fun spoolRoundTripsDecoderSamplesExactly() {
        val dir = File(Files.createTempDirectory("pcm").toFile(), "stt-pcm")
        val spool = PcmSpool(dir)
        val shorts = ShortArray(100_003) { ((it * 7919) % 65536 - 32768).toShort() }
        shorts[0] = Short.MIN_VALUE
        shorts[1] = Short.MAX_VALUE
        val floats = FloatArray(shorts.size) { shorts[it] / 32768f }
        val w = spool.open(jobId)
        var i = 0
        while (i < floats.size) {
            val n = minOf(1_600 + i % 977, floats.size - i)
            w.write(floats.copyOfRange(i, i + n))
            i += n
        }
        assertFalse("not complete before finish", spool.isComplete(jobId))
        w.finish()
        assertTrue(spool.isComplete(jobId))
        assertEquals(floats.size.toLong(), spool.samples(jobId))
        val back = FloatArray(spool.samples(jobId).toInt())
        spool.readInto(jobId, back)
        assertArrayEquals(floats, back, 0f)
        spool.delete(jobId)
        assertFalse(spool.isComplete(jobId))
    }

    @Test fun unfinishedSpoolIsNeverCompleteAndSweepKeepsOnlyCurrentJob() {
        val dir = Files.createTempDirectory("pcm").toFile()
        val spool = PcmSpool(dir)
        val w = spool.open(jobId)
        w.write(FloatArray(10))
        w.close()
        assertFalse(spool.isComplete(jobId))
        File(dir, "11111111-2222-3333-4444-555555555555.pcm").writeBytes(ByteArray(4))
        File(dir, "22222222-2222-3333-4444-555555555555.pcm").writeBytes(ByteArray(4))
        File(dir, "22222222-2222-3333-4444-555555555555.pcm.part").writeBytes(ByteArray(4))
        // A finished spool of a job that still has a checkpoint (waiting for charging) survives.
        spool.sweepExcept(jobId) { it.startsWith("2222") }
        assertEquals(setOf("$jobId.pcm.part", "22222222-2222-3333-4444-555555555555.pcm"), dir.list()!!.toSet())
        File(dir, "22222222-2222-3333-4444-555555555555.pcm").delete()
        spool.delete(jobId)
        assertEquals(0, dir.list()!!.size)
        spool.delete("../../bad")
    }
}
