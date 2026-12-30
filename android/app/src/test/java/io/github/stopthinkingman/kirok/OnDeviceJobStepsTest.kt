package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarOutcome
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceJobSteps
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpoint
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore
import io.github.stopthinkingman.kirok.network.stt.ondevice.closedOnFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

/** Checkpoint lifetime at the end of an on-device job: it goes only after the transcript is stored. */
class OnDeviceJobStepsTest {
    private val jobId = "0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b"
    private val ref = "dev:$jobId"
    private val words = listOf(TranscriptWord("안녕", 100, 900), TranscriptWord("하세요", 1300, 2300))
    private val store = SttCheckpointStore(Files.createTempDirectory("stt-jobs").toFile())

    /** Recognition finished and checkpointed, diarization still to do. */
    private fun recognized(): SttCheckpoint {
        val cp = SttCheckpoint(jobId = jobId, modelId = "m", diarizeEnabled = true)
        store.save(cp)
        store.appendSegment(cp, 1200, "안녕", words.take(1))
        store.appendSegment(cp, 2400, "하세요", words.drop(1))
        cp.passComplete = true
        store.saveState(cp)
        return cp
    }

    private fun speakers() = DiarOutcome.Assigned(words.map { it.copy(speaker = "speaker_1") })

    @Test fun aJobGoesOnWithItsOwnModel() {
        recognized()
        assertTrue(OnDeviceJobSteps.canGoOn(store, ref) { it == "m" })
        assertFalse(OnDeviceJobSteps.canGoOn(store, ref) { it == "chosen meanwhile" })
        assertFalse(OnDeviceJobSteps.canGoOn(store, "dev:gone") { true })
    }

    @Test fun theRecognizerIsClosedWhenTheNextModelCannotBeOpened() {
        var closed = 0
        val recognizer = AutoCloseable { closed++ }
        assertEquals("vad" to 0, recognizer.closedOnFailure { "vad" } to closed)
        val e = runCatching { recognizer.closedOnFailure { throw UnsatisfiedLinkError("vad") } }.exceptionOrNull()
        assertEquals("vad" to 1, e?.message to closed)
    }

    @Test
    fun cancelDuringDiarizationKeepsCheckpointAndNextRunContinuesThere() = runBlocking<Unit> {
        val cp = recognized()
        var saved = false
        val job = async {
            val worker = this
            OnDeviceJobSteps.diarize(cp, store) {
                worker.cancel() // the worker is stopped while the native call runs
                speakers()
            }
            OnDeviceJobSteps.saveThenDrop(ref, { saved = true; true }, { store.delete(jobId) })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(saved)

        val next = store.load(jobId)!!
        assertTrue("recognition is not repeated", next.passComplete)
        assertEquals(2400, next.processedUntilMs)
        assertEquals("안녕 하세요", next.text)
        assertNull("diarization is still to do", next.diarizeNote)
        OnDeviceJobSteps.diarize(next, store) { speakers() }
        assertTrue(next.diarized)
        assertTrue(store.exists(jobId))
        assertTrue(OnDeviceJobSteps.saveThenDrop(ref, { true }, { store.delete(jobId) }))
        assertFalse(store.exists(jobId))
    }

    @Test
    fun failedOrCancelledSaveKeepsCheckpoint() = runTest {
        recognized()
        for (failure in listOf(IOException("disk full"), CancellationException("stopped"))) {
            val thrown = runCatching { OnDeviceJobSteps.saveThenDrop(ref, { throw failure }, { store.delete(jobId) }) }.exceptionOrNull()
            assertEquals(failure.message, thrown?.message)
            assertEquals("안녕 하세요", store.load(jobId)!!.text)
        }
        // The row did not take the result (deleted meanwhile): the delete/start cleanup owns the file.
        assertFalse(OnDeviceJobSteps.saveThenDrop(ref, { false }, { store.delete(jobId) }))
        assertTrue(store.exists(jobId))
    }

    @Test
    fun dropRunsAfterSaveAndOnlyForOnDeviceJobs() = runTest {
        val calls = mutableListOf<String>()
        OnDeviceJobSteps.saveThenDrop(ref, { calls += "save"; true }, { calls += "drop $it" })
        OnDeviceJobSteps.saveThenDrop("br:x", { calls += "save"; true }, { calls += "drop $it" })
        OnDeviceJobSteps.saveThenDrop(null, { calls += "save"; true }, { calls += "drop $it" })
        assertEquals(listOf("save", "drop $ref", "save", "save"), calls)
    }

    @Test
    fun skippedDiarizationNoteIsStored() = runTest {
        val cp = recognized()
        OnDeviceJobSteps.diarize(cp, store) { DiarOutcome.Skipped(DiarizationRules.Skip.NO_SPEAKERS, "화자를 나누지 못했습니다") }
        assertEquals("화자를 나누지 못했습니다", store.load(jobId)!!.diarizeNote)
        assertFalse(cp.diarized)
    }
}
