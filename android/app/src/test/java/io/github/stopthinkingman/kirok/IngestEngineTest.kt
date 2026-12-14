package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.IngestSamples.INSTALL
import io.github.stopthinkingman.kirok.IngestSamples.ms
import io.github.stopthinkingman.kirok.IngestSamples.saf
import io.github.stopthinkingman.kirok.IngestSamples.settings
import io.github.stopthinkingman.kirok.IngestSamples.source
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.worker.BulkCap
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine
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

    @Test fun i5BulkArrivalIsHeldNotQueued() = runBlocking {
        val port = FakeIngestPort(listOf(voice), settings)
        val files = (1L..37L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it * 1000) }
        val r = engine(port).run(files)
        assertEquals(0, r.queued)
        assertEquals(37, r.bulkHeld)
        assertTrue(port.rows.values.all { it.state == RecordingState.DETECTED && !it.autoEligible && it.stateReason == BulkCap.REASON })
    }

    @Test fun i5CapIsTenFilesOrThreeHours() = runBlocking {
        val ten = FakeIngestPort(listOf(voice), settings)
        assertEquals(10, engine(ten).run((1L..10L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it) }).queued)
        val long = FakeIngestPort(listOf(voice), settings)
        val r = engine(long).run((1L..2L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it, durationMs = 100 * 60_000L) })
        assertEquals(2, r.bulkHeld)
        assertTrue(BulkCap.exceeded(11, 0))
        assertFalse(BulkCap.exceeded(10, BulkCap.MAX_TOTAL_MS))
    }

    @Test fun i5ApprovedBackfillIsTheOnlyException() = runBlocking {
        val files = (1L..15L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it) }
        val approved = files.map { "content://media/external/audio/media/${it.uri.substringAfterLast('/')}" }
        val src = voice.copy(approvedUrisJson = IngestEngine.encodeApproved(approved))
        val port = FakeIngestPort(listOf(src), settings)
        assertEquals(15, engine(port).run(files).queued)
        // files outside the approved list beyond the cap need confirmation again
        val more = (16L..30L).map { ms(it, "음성 $it.m4a", "Recordings/Voice Recorder/", cutoff + it) }
        assertEquals(15, engine(port).run(more).bulkHeld)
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
