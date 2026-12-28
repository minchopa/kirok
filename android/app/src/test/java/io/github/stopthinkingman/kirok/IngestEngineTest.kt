package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.IngestSamples.INSTALL
import io.github.stopthinkingman.kirok.IngestSamples.ms
import io.github.stopthinkingman.kirok.IngestSamples.saf
import io.github.stopthinkingman.kirok.IngestSamples.settings
import io.github.stopthinkingman.kirok.IngestSamples.source
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.worker.ArrivalCap
import io.github.stopthinkingman.kirok.worker.BulkCap
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine
import io.github.stopthinkingman.kirok.worker.SilenceCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** Detector pipeline invariants (V3_PLAUD_PLAN.md §3.3, §4.4 I2/I5). */
class IngestEngineTest {
    private val cutoff = INSTALL + 86_400_000L
    private val voice = source(1, "Recordings/Voice Recorder/", cutoff)

    private fun engine(port: FakeIngestPort, probe: FakeProbe = FakeProbe()) = IngestEngine(port, probe, ZoneOffset.UTC)

    @Test fun i2HundredPreCutoffFilesNoInsertNoHash() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe()
        val old = (1L..100L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff - it * 60_000) }
        val r = engine(port, probe).run(old, nowMs = cutoff + 1)
        assertEquals(0, port.inserts)
        assertEquals(0, probe.hashed.size)
        assertEquals(0, port.ledgerRows.size) // blocked files leave no ledger trace either
        assertEquals(100, r.blocked)
    }

    @Test fun admittedFileIsQueuedWithSourceAndContentTime() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val r = engine(port).run(listOf(ms(1, "음성 001.m4a", "Recordings/Voice Recorder/", cutoff + 5_000)))
        assertEquals(1, r.queued)
        val row = port.rows.values.single()
        assertEquals(RecordingState.QUEUED, row.state)
        assertEquals(1L, row.sourceId)
        assertEquals(cutoff + 5_000, row.contentTimeMs)
        // stored in the canonical form v2 used, volume kept separately
        assertEquals("content://media/external/audio/media/1", row.mediaUri)
        assertEquals("external_primary", row.volume)
    }

    @Test fun aProcessThatEndsRightAfterTheRowLeavesNothingBehind() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings.copy(autoCall = false))
        val probe = FakeProbe().apply { silentOf = { it.endsWith("/2") } }
        val all = listOf(
            ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1_000),
            ms(2, "음성 2.m4a", "Recordings/Voice Recorder/", cutoff + 2_000, durationMs = 3_000),
            ms(3, "음성 3.m4a", "Recordings/Voice Recorder/", cutoff + 3_000),
        )
        for (n in 1..3) {
            port.dieAtFound = n
            try { engine(port, probe).run(all); error("alive") } catch (_: Death) { }
            // What is stored is what the queue takes up when the process starts again.
            assertEquals(n, port.rows.size)
            for (r in port.rows.values) assertEquals(r.displayName, if (r.displayName == "음성 2.m4a") RecordingState.SKIPPED else RecordingState.QUEUED, r.state)
        }
        port.dieAtFound = 0
        assertEquals("nothing twice", 0, engine(port, probe).run(all).queued)
        assertEquals(3, port.inserts)
        assertEquals(2, port.rows.values.count(io.github.stopthinkingman.kirok.worker.TranscribeQueue::isRunnable))
        assertEquals(SilenceCheck.REASON, port.rows.values.single { it.state == RecordingState.SKIPPED }.stateReason)
    }

    @Test fun closedUntilSourcesMigrated() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings, migratedFlag = false)
        val probe = FakeProbe()
        engine(port, probe).run(listOf(ms(1, "음성 001.m4a", "Recordings/Voice Recorder/", cutoff + 5_000)))
        assertEquals(0, port.inserts)
        assertEquals(0, probe.hashed.size)
    }

    @Test fun oldContainerDateBlocksAfterHash() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe(mediaTime = { cutoff - 365 * 86_400_000L })
        val r = engine(port, probe).run(listOf(ms(1, "음성 001.m4a", "Recordings/Voice Recorder/", cutoff + 5_000)))
        assertEquals(0, port.inserts)
        assertEquals(1, r.blocked)
    }

    private fun files(ids: LongRange, minutes: Long = 1) =
        ids.map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it * 1000, durationMs = minutes * 60_000) }

    @Test fun manyNewRecordingsAreQueuedOldestFirst() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val r = engine(port).run(files(1L..12L).reversed())
        assertEquals(12, r.queued)
        assertEquals(0, r.bulkHeld)
        assertEquals((1L..12L).map { "음성 $it.m4a" }, port.rows.values.sortedBy { it.id }.map { it.displayName })
        // more than three hours at once
        val long = FakeIngestPort(listOf(voice), settings)
        assertEquals(2, engine(long).run(files(1L..2L, minutes = 100)).queued)
    }

    @Test fun theDayTakesFiftyAndTheRestIsHeld() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        assertEquals(49, engine(port).run(files(1L..49L)).queued)
        val r = engine(port).run(files(1L..60L))
        assertEquals(1, r.queued)
        assertEquals(10, r.bulkHeld)
        val held = port.rows.values.filter { it.stateReason == ArrivalCap.REASON }
        assertTrue(held.all { it.state == RecordingState.DETECTED && !it.autoEligible })
        assertEquals((51L..60L).map { "음성 $it.m4a" }, held.map { it.displayName }) // the newest wait
        // a day later the next one is queued again, and what was held stays held
        assertEquals(1, engine(port).run(files(1L..61L), nowMs = System.currentTimeMillis() + ArrivalCap.WINDOW_MS + 60_000).queued)
        assertEquals(10, port.rows.values.count { it.stateReason == ArrivalCap.REASON })
    }

    @Test fun theDayTakesTwentyFourHoursOfAudio() = runBlocking {
        val exact = FakeIngestPort(listOf(voice), settings)
        assertEquals(24, engine(exact).run(files(1L..24L, minutes = 60)).queued)
        val more = engine(exact).run(files(1L..26L, minutes = 60))
        assertEquals(0 to 2, more.queued to more.bulkHeld)
        assertFalse(ArrivalCap.exceeded(50, ArrivalCap.MAX_TOTAL_MS))
        assertTrue(ArrivalCap.exceeded(51, 0))
        assertTrue(ArrivalCap.exceeded(1, ArrivalCap.MAX_TOTAL_MS + 1))
    }

    @Test fun theIndexImportKeepsItsOwnCap() {
        assertTrue(BulkCap.exceeded(11, 0))
        assertFalse(BulkCap.exceeded(10, 3 * 3_600_000L))
        assertTrue(BulkCap.exceeded(1, 3 * 3_600_000L + 1))
    }

    @Test fun skippedHeldAndApprovedOnesDoNotUseUpTheDay() = runBlocking {
        val approved = (1L..60L).map { "content://media/external/audio/media/$it" }
        val src = voice.copy(approvedUrisJson = IngestEngine.encodeApproved(approved))
        val port = FakeIngestPort(listOf(src), settings)
        assertEquals(60, engine(port).run(files(1L..60L)).queued) // what the user saw and approved
        assertEquals(50, engine(port).run(files(61L..110L)).queued)
        assertEquals(1, engine(port).run(files(111L..111L)).bulkHeld)
        val off = FakeIngestPort(listOf(voice), settings.copy(autoVoice = false))
        assertEquals(60, engine(off).run(files(1L..60L)).skipped)
        off.settingsValue = settings
        assertEquals(1, engine(off).run(files(61L..61L)).queued)
    }

    // ---- files that are not finished

    @Test fun whatIsStillBeingWrittenIsReportedAndTakenLater() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe(duration = { 0 })
        val f = files(1L..4L)
        val uri = f.map { "content://media/external/audio/media/${it.uri.substringAfterLast('/')}" }
        probe.growing = setOf(uri[3])
        val r = engine(port, probe).run(listOf(f[0].copy(isPending = true), f[1].copy(sizeBytes = 0), f[2].copy(durationMs = 0), f[3]))
        assertEquals(uri.toSet(), r.left)
        assertEquals(4, r.unstable)
        assertEquals(0, port.inserts)
        probe.growing = emptySet()
        val later = engine(port, probe).run(f)
        assertEquals(4, later.queued)
        assertTrue(later.left.isEmpty())
    }

    @Test fun blockedAndKnownFilesAreNotWaitedFor() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val old = ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff - 60_000).copy(sizeBytes = 0)
        val elsewhere = ms(2, "노래.m4a", "Music/", cutoff + 1).copy(isPending = true)
        assertTrue(engine(port).run(listOf(old, elsewhere)).left.isEmpty())
    }

    @Test fun anUnreadableFileIsReadAgainWhileItHasTries() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe(shaOf = { null })
        val f = files(1L..1L)
        assertEquals(1, engine(port, probe).run(f).unstable)
        port.tries = { _, _ -> false }
        assertEquals(1, engine(port, probe).run(f).unstable)
        assertEquals(1, probe.hashed.size) // not read, but still reported as left out
        port.tries = { _, _ -> true }
        probe.shaOf = { "sha" }
        val r = engine(port, probe).run(f)
        assertEquals(1, r.queued)
        assertTrue(r.left.isEmpty())
    }

    // ---- short recordings

    @Test fun shortSpeechIsQueuedAndSilenceIsNot() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe()
        fun f(id: Long, ms: Long) = ms(id, "음성 $id.m4a", "Recordings/Voice Recorder/", cutoff + id * 1000, durationMs = ms)
        probe.silentOf = { it.endsWith("/2") || it.endsWith("/5") }
        val r = engine(port, probe).run(listOf(f(1, 3_000), f(2, 3_000), f(3, 999), f(4, 9_999), f(5, 10_000)))
        assertEquals(3, r.queued)
        assertEquals(2, r.skipped)
        val rows = port.rows.values.associateBy { it.displayName }
        assertEquals(SilenceCheck.REASON, rows["음성 2.m4a"]!!.stateReason)
        assertEquals(RecordingState.SKIPPED, rows["음성 2.m4a"]!!.state)
        assertEquals("1초 미만 녹음이라 자동 처리에서 제외했습니다", rows["음성 3.m4a"]!!.stateReason)
        assertEquals(listOf("1", "2", "4"), probe.measured.map { it.substringAfterLast('/') }) // only what would be sent and is under 10 s
    }

    @Test fun whatCannotBeMeasuredIsNotDropped() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe().apply { silentOf = { null } }
        assertEquals(1, engine(port, probe).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1, durationMs = 3_000))).queued)
    }

    @Test fun ownMinimumLengthStays() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings.copy(minDurationSec = 30))
        engine(port).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1, durationMs = 29_000)))
        assertEquals("30초 미만 녹음이라 자동 처리에서 제외했습니다", port.rows.values.single().stateReason)
    }

    @Test fun theTimeOfTheFileIsHandedOn() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        engine(port).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1_000, modifiedMs = cutoff + 61_000)))
        assertEquals(cutoff + 61_000, port.foundAt.values.single())
    }

    @Test fun approvedListOnlyBackfillIsHeld() = runBlocking {
        val f = ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1)
        val src = voice.copy(approvedUrisJson = IngestEngine.encodeApproved(listOf("content://media/external/audio/media/1")), approvedListOnly = true)
        val port = FakeIngestPort(listOf(src), settings)
        assertEquals(1, engine(port).run(listOf(f)).held)
        assertEquals(IngestEngine.LIST_ONLY_REASON, port.rows.values.single().stateReason)
    }

    @Test fun autoProcessOffFolderListsOnly() = runBlocking {
        val port = FakeIngestPort(listOf(voice.copy(autoProcess = false)), settings)
        val r = engine(port).run(listOf(ms(1, "음성 001.m4a", "Recordings/Voice Recorder/", cutoff + 5_000)))
        assertEquals(1, r.held)
        val row = port.rows.values.single()
        assertEquals(RecordingState.DETECTED, row.state)
        assertFalse(row.autoEligible)
    }

    @Test fun duplicateShaGoesToLedgerAndIsNotHashedAgain() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe(shaOf = { "same" })
        engine(port, probe).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1)))
        val copy = ms(2, "음성 1 (2).m4a", "Recordings/Voice Recorder/", cutoff + 2)
        engine(port, probe).run(listOf(copy))
        assertEquals(1, port.inserts)
        assertEquals(ScanLedgerEntity.VERDICT_DUPLICATE, port.ledgerRows.values.single().verdict)
        val before = probe.hashed.size
        engine(port, probe).run(listOf(copy))
        assertEquals(before, probe.hashed.size) // ledger: unchanged file is not re-hashed
        engine(port, probe).run(listOf(copy.copy(modifiedMs = cutoff + 99)))
        assertEquals(before + 1, probe.hashed.size) // changed → evaluated again
    }

    @Test fun unreadableIsRecordedInLedger() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        engine(port, FakeProbe(shaOf = { null })).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1)))
        assertEquals(ScanLedgerEntity.VERDICT_UNREADABLE, port.ledgerRows.values.single().verdict)
        assertEquals(0, port.inserts)
    }

    @Test fun sameFileThroughMediaStoreAndSafIsIngestedOnce() = runBlocking {
        val tree = "content://com.android.externalstorage.documents/tree/primary%3ARecordings"
        val port = FakeIngestPort(listOf(voice.copy(treeUri = tree)), settings)
        val probe = FakeProbe(shaOf = { "x:$it" }) // different "hash" per URI: only the location match can stop it
        engine(port, probe).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1)))
        val viaSaf = IngestCandidate(
            uri = "$tree/document/primary%3ARecordings%2FVoice%20Recorder%2F%EC%9D%8C%EC%84%B1%201.m4a",
            displayName = "음성 1.m4a", relativePath = "Recordings/Voice Recorder/", volume = "external_primary",
            mimeType = "audio/mp4", sizeBytes = 1001, durationMs = 0, dateAddedMs = null, modifiedMs = cutoff + 1, fromSaf = true,
        )
        val hashedBefore = probe.hashed.size
        engine(port, probe).run(listOf(viaSaf))
        assertEquals(1, port.inserts)
        assertEquals(hashedBefore, probe.hashed.size) // matched before hashing
        // the other order: MediaStore sees a file first ingested through SAF
        val port2 = FakeIngestPort(listOf(voice.copy(treeUri = tree)), settings)
        engine(port2, probe).run(listOf(viaSaf))
        engine(port2, probe).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1)))
        assertEquals(1, port2.inserts)
    }

    @Test fun volumeSpecificUriIsNotNew() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val probe = FakeProbe()
        val f = ms(7, "음성 7.m4a", "Recordings/Voice Recorder/", cutoff + 1)
        engine(port, probe).run(listOf(f))
        engine(port, probe).run(listOf(f.copy(uri = "content://media/external/audio/media/7")))
        assertEquals(1, port.inserts)
        assertEquals(1, probe.hashed.size)
    }

    @Test fun otherVolumeDoesNotMatchPrimaryRule() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val r = engine(port).run(listOf(ms(1, "음성 1.m4a", "Recordings/Voice Recorder/", cutoff + 1, volume = "1234-abcd")))
        assertEquals(0, port.inserts)
        assertEquals(1, r.blocked)
    }

    @Test fun safSourceGovernsItsTree() = runBlocking {
        val tree = "content://com.example.cloud/tree/root"
        val port = FakeIngestPort(listOf(saf(5, tree, cutoff)), settings)
        val c = IngestCandidate(
            uri = "$tree/document/a1", displayName = "meeting.m4a", relativePath = null, volume = null, mimeType = null,
            sizeBytes = 10, durationMs = 0, dateAddedMs = null, modifiedMs = cutoff + 10, fromSaf = true,
        )
        val r = engine(port).run(listOf(c, c.copy(uri = "$tree/document/a2", modifiedMs = cutoff - 10), c.copy(uri = "$tree/document/a3", modifiedMs = null)))
        assertEquals(1, r.queued)
        assertEquals(2, r.blocked) // one before the cut-off, one without any time (I3)
        assertEquals(5L, port.rows.values.single().sourceId)
    }
}
