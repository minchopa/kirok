package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.DIARIZATION_MAX_MS
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.DiarizeNotes
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.worker.TranscribeQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiarizeNotesTest {
    private fun note(engine: SttEngineId, ms: Long, diarized: Boolean = false, max: Long? = engine.caps.diarizeMaxMs) =
        DiarizeNotes.forRemote(engine, ms, max, TranscriptionOptions(ms, diarizeMaxMs = max).diarize, diarized)

    private val tooLong = "15분이 넘는 녹음이라 Gemini 화자 분리를 쓰지 못했습니다"
    private val notFound = "화자를 구분하지 못했습니다"
    private val unknown = "녹음 길이를 알 수 없어 화자 분리를 건너뛰었습니다"
    private val pc = "PC 로컬 전사는 화자 분리를 지원하지 않습니다"

    @Test fun everySituationHasItsWords() {
        assertEquals(tooLong, note(SttEngineId.GEMINI, DIARIZATION_MAX_MS + 1))
        assertEquals(notFound, note(SttEngineId.GEMINI, DIARIZATION_MAX_MS))
        assertEquals(unknown, note(SttEngineId.GEMINI, 0))
        assertEquals(unknown, note(SttEngineId.MAI_2_5, -1))
        assertEquals(notFound, note(SttEngineId.MAI_2_5, 60 * 60_000L))
        for (ms in listOf(0L, 60_000L, 20 * 60_000L)) assertEquals(pc, note(SttEngineId.LOCAL_COHERE, ms))
        // The limit of the model that was used, not a fixed number.
        assertEquals("60분이 넘는 녹음이라 Gemini 화자 분리를 쓰지 못했습니다", note(SttEngineId.GEMINI, 61 * 60_000L, max = 60 * 60_000L))
        assertEquals("30분이 넘는 녹음이라 MAI 화자 분리를 쓰지 못했습니다", note(SttEngineId.MAI_2_5, 31 * 60_000L, max = 30 * 60_000L))
        for (e in SttEngineId.entries) for (ms in listOf(0L, 60_000L, 20 * 60_000L)) assertNull(note(e, ms, diarized = true))
        assertNull("it writes its own", note(SttEngineId.ON_DEVICE, 60_000))
    }

    @Test fun olderTranscriptsAreExplainedByEngineAndLength() {
        fun old(engine: String?, ms: Long) = DiarizeNotes.of(Transcript("x", engine = engine), ms)
        assertEquals(tooLong, old(null, 20 * 60_000L))
        assertEquals(tooLong, old("gemini-transcribe-1", 20 * 60_000L))
        assertEquals(notFound, old(null, 10 * 60_000L))
        assertEquals(unknown, old(null, 0))
        assertEquals(notFound, old("mai-transcribe-2.5", 20 * 60_000L))
        assertEquals(pc, old("cohere-transcribe-2.0-nano", 20 * 60_000L))
        assertEquals("화자를 나누지 않은 전사입니다", old("ondevice:any", 20 * 60_000L))
        assertEquals("a stored note stays", "메모", DiarizeNotes.of(Transcript("x", diarizeNote = "메모"), 0))
    }

    @Test fun fifteenMinutesIsNeverBlamedOnAShorterRecording() {
        for (engine in listOf(null, "gemini-transcribe-1", "mai-transcribe-2.5", "cohere-x", "ondevice:x"))
            for (ms in listOf(0L, 1L, 60_000L, DIARIZATION_MAX_MS - 1, DIARIZATION_MAX_MS))
                assertFalse("$engine $ms", "넘는" in DiarizeNotes.of(Transcript("x", engine = engine), ms))
    }

    private val row = RecordingEntity(id = 1, mediaUri = "content://media/external/audio/media/1", displayName = "a", source = RecordingSource.VOICE,
        sizeBytes = 10, durationMs = 0, dateAddedSec = 1, state = RecordingState.QUEUED)

    @Test fun aMissingLengthIsMeasuredAndSaved() = runBlocking {
        val saved = mutableListOf<Long>()
        suspend fun run(rec: RecordingEntity, measured: Long) = TranscribeQueue.withDuration(rec, { measured }) { saved += it; rec.copy(durationMs = it) }
        assertEquals(60_000L, run(row, 60_000).durationMs)
        assertEquals(listOf(60_000L), saved)
        assertTrue(TranscriptionOptions(run(row, 60_000).durationMs).diarize)
        saved.clear()
        assertEquals("a known length is not measured", 5L, run(row.copy(durationMs = 5), 60_000).durationMs)
        val still = run(row, 0)
        assertEquals(0L, still.durationMs)
        assertFalse("speakers are not asked for", TranscriptionOptions(still.durationMs).diarize)
        assertEquals(unknown, note(SttEngineId.GEMINI, still.durationMs))
        assertTrue(saved.isEmpty())
        // Another worker saved a length meanwhile: that one counts.
        assertEquals(7L, TranscribeQueue.withDuration(row, { 60_000 }) { row.copy(durationMs = 7) }.durationMs)
    }
}
