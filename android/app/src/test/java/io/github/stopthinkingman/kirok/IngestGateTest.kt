package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.IngestSamples.INSTALL
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.worker.IngestGate
import io.github.stopthinkingman.kirok.worker.IngestGate.BlockReason
import io.github.stopthinkingman.kirok.worker.IngestGate.FileTimes
import io.github.stopthinkingman.kirok.worker.IngestGate.Verdict
import io.github.stopthinkingman.kirok.worker.MediaDates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** V3_PLAUD_PLAN.md §4.3 / §4.4 (I1, I3) — the single cut-off decision. */
class IngestGateTest {
    private val cutoff = INSTALL + 3_600_000
    private val src = IngestSamples.source(1, "Recordings/", cutoff)
    private fun eval(t: FileTimes, s: WatchSourceEntity? = src, auto: Boolean = true) = IngestGate.evaluate(t, s, INSTALL, auto)

    @Test fun admitsAfterCutoffWithEarliestContentTime() {
        val v = eval(FileTimes(cutoff + 10_000, cutoff + 5_000, cutoff + 60_000))
        assertEquals(Verdict.Admit(true, cutoff + 5_000), v)
    }

    @Test fun dateAddedBeforeCutoffBlocks() {
        assertEquals(Verdict.Block(BlockReason.BEFORE_CUTOFF), eval(FileTimes(cutoff - 1_000, cutoff + 5_000, null)))
    }

    @Test fun anyOldContentTimeBlocks() {
        // copied old recording: new DATE_ADDED/modified, but the file name (or container) is old
        assertEquals(Verdict.Block(BlockReason.BEFORE_CUTOFF), eval(FileTimes(cutoff + 1, cutoff + 1, cutoff - 86_400_000)))
        assertEquals(Verdict.Block(BlockReason.BEFORE_CUTOFF), eval(FileTimes(cutoff + 1, null, null, cutoff - 5_000)))
    }

    @Test fun sameSecondPasses() {
        val c = 1_700_000_123_456L
        val s = src.copy(cutoffMs = c)
        assertTrue(IngestGate.evaluate(FileTimes(1_700_000_123_000L, null, null), s, 0, true) is Verdict.Admit)
        assertEquals(Verdict.Block(BlockReason.BEFORE_CUTOFF), IngestGate.evaluate(FileTimes(1_700_000_122_999L, null, null), s, 0, true))
    }

    @Test fun i3UnknownTimeNeverAdmitted() {
        assertEquals(Verdict.Block(BlockReason.TIME_UNKNOWN), eval(FileTimes(null, null, null, null)))
        assertEquals(Verdict.Block(BlockReason.TIME_UNKNOWN), eval(FileTimes(null, 0, null, null)))
        // junk container dates (before 2000) are not a time
        assertEquals(Verdict.Block(BlockReason.TIME_UNKNOWN), eval(FileTimes(null, null, null, 1_000L)))
    }

    @Test fun safWithoutDateAddedUsesContentTime() {
        assertEquals(Verdict.Admit(true, cutoff + 1_000), eval(FileTimes(null, cutoff + 1_000, null)))
    }

    @Test fun sourceStates() {
        assertEquals(Verdict.Block(BlockReason.NO_SOURCE), eval(FileTimes(cutoff + 1, null, null), null))
        assertEquals(Verdict.Block(BlockReason.SOURCE_OFF), eval(FileTimes(cutoff + 1, null, null), src.copy(enabled = false)))
        assertEquals(Verdict.Block(BlockReason.NO_SOURCE), eval(FileTimes(cutoff + 1, null, null), src.copy(removedAtMs = 5)))
        assertEquals(Verdict.Block(BlockReason.NO_SOURCE), eval(FileTimes(cutoff + 1, null, null), src.copy(mode = WatchSourceEntity.MODE_EXCLUDE)))
    }

    @Test fun autoFlagNeedsFolderAndGlobalSwitch() {
        val t = FileTimes(cutoff + 1_000, null, null)
        assertEquals(Verdict.Admit(false, cutoff + 1_000), eval(t, src.copy(autoProcess = false)))
        assertEquals(Verdict.Admit(false, cutoff + 1_000), eval(t, auto = false))
    }

    @Test fun pastCutoffOnlyHonouredWhenConfirmed() {
        val past = src.copy(cutoffMs = INSTALL - 7 * 86_400_000L)
        val t = FileTimes(INSTALL - 86_400_000L, null, null)
        assertEquals(Verdict.Block(BlockReason.BEFORE_CUTOFF), IngestGate.evaluate(t, past, INSTALL, true))
        assertTrue(IngestGate.evaluate(t, past.copy(cutoffConfirmedAtMs = INSTALL), INSTALL, true) is Verdict.Admit)
        // future cut-offs ("다음 주부터") are fine without confirmation
        assertEquals(INSTALL + 1, IngestGate.effectiveCutoff(src.copy(cutoffMs = INSTALL + 1), INSTALL))
    }

    @Test fun mediaDates() {
        assertEquals(1_734_103_812_000L, MediaDates.parse("20241213T153012.000Z"))
        assertNull(MediaDates.parse("19040101T000000.000Z"))
        assertNull(MediaDates.parse("garbage"))
        assertNull(MediaDates.parse(null))
    }
}
