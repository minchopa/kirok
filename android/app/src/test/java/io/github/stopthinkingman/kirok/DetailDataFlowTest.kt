package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.ui.detail.DetailData
import io.github.stopthinkingman.kirok.ui.detail.DetailDataFlow
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.Executors

/** Detail data: parsing off the caller's thread, once per transcript text; edits show at once. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DetailDataFlowTest {
    private fun js(vararg words: String) = Json.encodeToString(
        Transcript.serializer(),
        Transcript(words.joinToString(" "), words.mapIndexed { i, w -> TranscriptWord(w, i * 1000L, i * 1000L + 500, "speaker_${i + 1}") }, diarized = true),
    )
    private fun rec(json: String?, text: String? = "본문") = RecordingEntity(
        id = 1, mediaUri = "u", displayName = "d", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 1, dateAddedSec = 1,
        state = RecordingState.DONE, transcriptText = text, transcriptJson = json,
    )
    private fun edit(ws: Int, text: String? = null, speaker: String? = null) =
        TranscriptEditEntity(recordingId = 1, wordStart = ws, text = text, speaker = speaker, updatedAtMs = 1)

    @Test fun parsesOncePerTranscriptAndShowsEditsAndSpeakersAtOnce() = runTest {
        var parses = 0
        var builds = 0
        val rows = MutableStateFlow<RecordingEntity?>(rec(js("안녕", "네")))
        val edits = MutableStateFlow(emptyList<TranscriptEditEntity>())
        val seen = mutableListOf<DetailData?>()
        val flow = DetailDataFlow(
            UnconfinedTestDispatcher(testScheduler),
            parseTranscript = { parses++; Json.decodeFromString(Transcript.serializer(), it) },
            build = { t, e -> builds++; EffectiveTranscript.build(t, e) },
        )
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { flow.of(rows, edits).collect { seen += it } }
        assertEquals(listOf("안녕", "네"), seen.last()!!.effective.map { it.text })

        // Row changes that leave the transcript alone: star, state, note, the edited plain text.
        rows.value = rows.value!!.copy(starred = true)
        rows.value = rows.value!!.copy(userNote = "메모", updatedAtMs = 9, transcriptText = "고친 본문")
        assertEquals("메모", seen.last()!!.rec.userNote)
        assertEquals(1, parses)
        assertEquals(1, builds)
        assertSame(seen.first()!!.effective, seen.last()!!.effective)

        edits.value = listOf(edit(0, text = "안녕하세요"))
        assertEquals("안녕하세요", seen.last()!!.effective[0].text)
        edits.value = listOf(edit(0, text = "안녕하세요"), edit(1, speaker = "speaker_1"))
        assertEquals("speaker_1", seen.last()!!.effective[1].speaker)
        assertEquals(1, parses)
        assertEquals(3, builds)

        // Transcribed again: never the new transcript with the old utterances.
        rows.value = rows.value!!.copy(transcriptJson = js("다시"))
        assertEquals(2, parses)
        seen.filterNotNull().forEach { d -> assertEquals(d.transcript!!.words.size, d.effective.size) }
        assertEquals(1, seen.last()!!.effective.size)

        rows.value = null
        assertNull(seen.last())
        job.cancel()
    }

    @Test fun fallsBackToPlainText() = runTest {
        val flow = DetailDataFlow(UnconfinedTestDispatcher(testScheduler))
        for (json in listOf(null, "{깨진")) {
            val d = flow.of(flowOf(rec(json)), flowOf(emptyList())).first()!!
            assertEquals("본문", d.transcript!!.text)
            assertEquals("본문", d.effective.single().text)
        }
        val none = flow.of(flowOf(rec(null, null)), flowOf(emptyList())).first()!!
        assertNull(none.transcript)
        assertEquals(0, none.effective.size)
    }

    @Test fun parsingRunsOnTheGivenContext() = runBlocking {
        Executors.newSingleThreadExecutor { Thread(it, "detail-parse") }.asCoroutineDispatcher().use { ctx ->
            var thread = ""
            DetailDataFlow(ctx, parseTranscript = { thread = Thread.currentThread().name; Transcript("x") })
                .of(flowOf(rec("{}")), flowOf(emptyList())).first()
            assertEquals("detail-parse", thread.substringBefore(" @"))
        }
    }
}
