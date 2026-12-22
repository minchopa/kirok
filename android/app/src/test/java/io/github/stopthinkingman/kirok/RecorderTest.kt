package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.IngestSamples.INSTALL
import io.github.stopthinkingman.kirok.IngestSamples.ms
import io.github.stopthinkingman.kirok.IngestSamples.settings
import io.github.stopthinkingman.kirok.IngestSamples.source
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.recorder.Adts
import io.github.stopthinkingman.kirok.recorder.InterruptionPolicy
import io.github.stopthinkingman.kirok.recorder.InterruptionPolicy.Action
import io.github.stopthinkingman.kirok.recorder.RecorderClock
import io.github.stopthinkingman.kirok.recorder.RecorderStopFlow
import io.github.stopthinkingman.kirok.recorder.RecorderStorage
import io.github.stopthinkingman.kirok.util.MediaUris
import io.github.stopthinkingman.kirok.worker.IngestEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.ZoneOffset

/** §5 in-app recording: crash-tolerant ADTS stream, positions, call interruptions, no double detection. */
class RecorderTest {
    private fun frames(n: Int, size: (Int) -> Int = { 100 + it % 50 }): Pair<ByteArray, List<ByteArray>> {
        val out = ByteArrayOutputStream()
        val payloads = (0 until n).map { i -> ByteArray(size(i)) { (i * 31 + it).toByte() } }
        payloads.forEach { Adts.write(out, it) }
        return out.toByteArray() to payloads
    }

    private fun readAll(bytes: ByteArray): List<Adts.Frame> {
        val r = Adts.Reader(ByteArrayInputStream(bytes))
        return generateSequence { r.next() }.toList()
    }

    @Test fun adtsHeaderMatchesSpec() {
        val h = Adts.header(93) // frame length 100
        assertEquals(7, h.size)
        assertEquals(0xFF, h[0].toInt() and 0xFF)
        assertEquals(0xF1, h[1].toInt() and 0xFF) // MPEG-4, layer 0, no CRC
        assertEquals(1, (h[2].toInt() shr 6) and 3) // profile LC
        assertEquals(3, (h[2].toInt() shr 2) and 0xF) // 48 kHz
        val len = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) shr 5)
        assertEquals(100, len)
        // csd-0 for AAC-LC 48 kHz mono = 0x11 0x88
        assertArrayEquals(byteArrayOf(0x11, 0x88.toByte()), Adts.audioSpecificConfig(48_000, 1))
        assertArrayEquals(byteArrayOf(0x12, 0x10), Adts.audioSpecificConfig(44_100, 2))
    }

    @Test fun roundTrip() {
        val (bytes, payloads) = frames(200)
        val got = readAll(bytes)
        assertEquals(200, got.size)
        got.forEachIndexed { i, f -> assertArrayEquals(payloads[i], f.payload); assertEquals(48_000, f.sampleRate); assertEquals(1, f.channels) }
    }

    @Test fun processKilledMidWriteKeepsEverythingBeforeTheCut() {
        val (bytes, payloads) = frames(50)
        // cut at every possible byte inside the last frames: all whole frames survive, the partial one is dropped
        var offset = 0
        val ends = payloads.map { offset += it.size + Adts.HEADER; offset }
        for (cut in (ends[47] + 1) until ends[48]) {
            assertEquals("cut at $cut", 48, readAll(bytes.copyOf(cut)).size)
        }
        assertEquals(0, readAll(ByteArray(0)).size)
        assertEquals(0, readAll(bytes.copyOf(3)).size)
    }

    @Test fun garbageBetweenFramesIsSkipped() {
        val (a, pa) = frames(3)
        val (b, pb) = frames(2)
        val junk = byteArrayOf(0x00, 0xFF.toByte(), 0x00, 0x12, 0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte(), 0x00, 0x1F, 0xFC.toByte())
        val got = readAll(a + junk + b)
        assertEquals(5, got.size)
        assertArrayEquals(pb[1], got[4].payload)
        assertArrayEquals(pa[0], got[0].payload)
    }

    @Test fun positionsComeFromEncodedSamplesNotTheWallClock() {
        assertEquals(1000, RecorderClock.ms(48_000))
        assertEquals(0, RecorderClock.ms(0))
        // 2 hours of frames → duration, and frame timestamps are monotonic
        val frames2h = 2L * 3600 * 48_000 / Adts.SAMPLES_PER_FRAME
        assertEquals(2L * 3600 * 1000, RecorderClock.durationMs(frames2h))
        assertEquals(21_333, RecorderClock.frameTimeUs(1))
        // 64 kbps ≈ 29 MB per hour (§5.3)
        assertEquals(28, 64_000L / 8 * 3600 / 1_000_000)
    }

    @Test fun storageLimits() {
        assertFalse(RecorderStorage.canStart(199L shl 20))
        assertTrue(RecorderStorage.canStart(200L shl 20))
        assertTrue(RecorderStorage.mustStop(49L shl 20))
        assertFalse(RecorderStorage.mustStop(51L shl 20))
        // Saving a 100 MB recording needs two more copies of it.
        assertTrue(RecorderStorage.mustStop(249L shl 20, partBytes = 100L shl 20))
        assertFalse(RecorderStorage.mustStop(250L shl 20, partBytes = 100L shl 20))
    }

    @Test fun repeatedReadErrorsEndTheRecording() {
        val limit = io.github.stopthinkingman.kirok.recorder.ReadErrorLimit(max = 3)
        assertEquals(listOf(false, false, false, false, false, true), listOf(-3, -3, 4096, -3, -3, -3).map(limit::failed))
    }

    // ---- §5.6 calls

    @Test fun cannotStartDuringACall() {
        assertTrue(InterruptionPolicy.canStart(InterruptionPolicy.MODE_NORMAL))
        assertFalse(InterruptionPolicy.canStart(InterruptionPolicy.MODE_IN_CALL))
        assertFalse(InterruptionPolicy.canStart(InterruptionPolicy.MODE_IN_COMMUNICATION))
        assertFalse(InterruptionPolicy.canStart(InterruptionPolicy.MODE_RINGTONE))
    }

    @Test fun callPausesAndResumesTwoSecondsAfterItEnds() {
        val p = InterruptionPolicy()
        assertNull(p.onMode(InterruptionPolicy.MODE_NORMAL, 0))
        assertEquals(Action.AutoPause("통화로 일시정지"), p.onMode(InterruptionPolicy.MODE_RINGTONE, 1_000))
        assertTrue(p.paused)
        assertNull(p.onMode(InterruptionPolicy.MODE_IN_CALL, 3_000)) // still the same interruption
        assertNull(p.tick(60_000))
        assertNull(p.onMode(InterruptionPolicy.MODE_NORMAL, 100_000))
        assertNull(p.tick(101_000))
        assertTrue(p.paused) // no silence recorded right after hang-up
        assertEquals(Action.AutoResume("재개"), p.tick(102_000))
        assertFalse(p.paused)
    }

    @Test fun silencedInputPausesToo() {
        val p = InterruptionPolicy()
        assertEquals(Action.AutoPause("다른 앱이 마이크를 사용해 일시정지"), p.onSilenced(true, 0))
        assertNull(p.onSilenced(false, 500))
        assertNull(p.tick(1_000))
        // flapping: silenced again before the delay → stays paused, timer restarts
        assertNull(p.onSilenced(true, 1_500))
        assertNull(p.onSilenced(false, 2_000))
        assertNull(p.tick(3_500))
        assertEquals(Action.AutoResume("재개"), p.tick(4_000))
    }

    @Test fun userPauseIsNeverAutoResumed() {
        val p = InterruptionPolicy()
        p.userPause(0)
        assertNull(p.onMode(InterruptionPolicy.MODE_IN_CALL, 10))
        assertNull(p.onMode(InterruptionPolicy.MODE_NORMAL, 20))
        assertNull(p.tick(60_000))
        assertTrue(p.paused)
        // resuming during a call is refused (would record silence)
        val q = InterruptionPolicy()
        q.onMode(InterruptionPolicy.MODE_IN_CALL, 0)
        assertFalse(q.userResume(10))
        q.onMode(InterruptionPolicy.MODE_NORMAL, 20)
        assertTrue(q.userResume(30))
        assertFalse(q.paused)
    }

    @Test fun longPauseRemindsOnce() {
        val p = InterruptionPolicy()
        p.userPause(0)
        assertNull(p.tick(9 * 60_000L))
        assertEquals(Action.RemindPaused, p.tick(10 * 60_000L))
        assertNull(p.tick(20 * 60_000L))
    }

    // ---- §5.4 no double detection

    @Test fun ownRecordingIsNotDetectedAgainWhenRecordingsFolderIsWatched() = runBlocking {
        val cutoff = INSTALL
        val port = FakeIngestPort(listOf(source(1, "Recordings/", cutoff)), settings)
        // M4aFinalizer: MediaStore insert returns a volume-specific URI; the row is stored canonical BEFORE IS_PENDING=0.
        val inserted = "content://media/external_primary/audio/media/42"
        port.insert(
            RecordingEntity(
                mediaUri = MediaUris.canonical(inserted), displayName = "녹음 20261214_101500.m4a", source = RecordingSource.RECORDED,
                sizeBytes = 1042, durationMs = 60_000, dateAddedSec = (cutoff + 10_000) / 1000, audioSha256 = "sha:own",
                autoEligible = false, state = RecordingState.QUEUED,
            ),
        )
        val probe = FakeProbe()
        val r = IngestEngine(port, probe, ZoneOffset.UTC).run(listOf(ms(42, "녹음 20261214_101500.m4a", "Recordings/Kirok/", cutoff + 10_000)))
        assertEquals(1, port.inserts) // only the recorder's own row
        assertEquals(0, probe.hashed.size) // matched by URI, not even hashed
        assertEquals(0, r.queued)
        assertEquals("content://media/external/audio/media/42", MediaUris.canonical(inserted))
    }
    @Test fun stopFlowNeverFinalizesWhileRecordingThreadHasNotStopped() = runBlocking {
        var awaited = false
        var finalized = false
        val timedOut = RecorderStopFlow.run(
            awaitStart = { awaited = true },
            joinWorker = { false },
            hasSession = { true },
            finalize = { finalized = true; RecorderStopFlow.Finalize.Saved(1L) },
        )
        assertTrue(awaited)
        assertFalse("finalizer must not touch a still-writing .part file", finalized)
        assertNull(timedOut.recordingId)
        assertEquals(RecorderStopFlow.STOP_TIMED_OUT, timedOut.message)

        val saved = RecorderStopFlow.run(
            awaitStart = {},
            joinWorker = { true },
            hasSession = { true },
            finalize = { RecorderStopFlow.Finalize.Saved(42L) },
        )
        assertEquals(42L, saved.recordingId)
        assertNull(saved.message)

        val empty = RecorderStopFlow.run({}, { true }, { true }) { RecorderStopFlow.Finalize.Saved(null) }
        assertNull(empty.recordingId)
        assertEquals(RecorderStopFlow.NOTHING_RECORDED, empty.message)

        val failed = RecorderStopFlow.run({}, { true }, { true }) { RecorderStopFlow.Finalize.Failed }
        assertNull(failed.recordingId)
        assertEquals(RecorderStopFlow.SAVE_FAILED, failed.message)

        val noSession = RecorderStopFlow.run({}, { true }, { false }) { error("must not finalize without a session") }
        assertEquals(RecorderStopFlow.SAVE_FAILED, noSession.message)
    }

}
