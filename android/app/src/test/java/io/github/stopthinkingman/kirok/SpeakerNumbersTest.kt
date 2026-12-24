package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.ask.CrossAsk
import io.github.stopthinkingman.kirok.data.ask.CrossDoc
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.SpeakerIds
import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.export.PdfLayout
import io.github.stopthinkingman.kirok.data.export.SrtFormatter
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The numbers on the screen after "다시 나누기", the same everywhere, and the colors. */
class SpeakerNumbersTest {
    private fun names(vararg ids: String, aliases: Map<String, String> = emptyMap()) = SpeakerLabels.names(ids.toList(), aliases).values.toList()
    private fun said(vararg by: String?) = Transcript("t", by.mapIndexed { i, s -> TranscriptWord("말$i", i * 10_000L, i * 10_000L + 5_000, s) }, diarized = true)

    @Test fun `separated again the numbers start at 1`() {
        assertEquals(listOf("화자 1", "화자 2", "화자 3"), names("speaker_3", "speaker_4", "speaker_5"))
        assertEquals("the number is the speaker's, not the order's", listOf("화자 2", "화자 1"), names("speaker_4", "speaker_3"))
        assertEquals(listOf("가람", "화자 2", "나"), names("speaker_3", "speaker_4", "speaker_5", aliases = mapOf("speaker_3" to "가람", "speaker_5" to "나")))
        assertEquals("one more by hand, after a gap", listOf("화자 1", "화자 2", "화자 3"), names("speaker_3", "speaker_4", "speaker_9"))
        assertEquals(listOf("화자 1", "화자 2"), names("speaker_9", "speaker_10"))
    }

    /** Their summaries mention these numbers, and nothing says that they are old. */
    @Test fun `a transcript that has a speaker 1 keeps its numbers`() {
        assertEquals(listOf("화자 2", "화자 1"), names("speaker_2", "speaker_1"))
        assertEquals(listOf("화자 1", "화자 3"), names("speaker_1", "speaker_3"))
        assertEquals(listOf("화자 1", "화자 3"), names("1", "3"))
        assertEquals(listOf("화자 1", "화자 2"), names("spk1", "spk0"))
    }

    @Test fun `the labels themselves go on, so nobody inherits a name`() {
        assertEquals("speaker_6", SpeakerIds.next(listOf("speaker_3", "speaker_4", "speaker_5")))
    }

    @Test fun `a number the user wrote as a name stands and the other speaker gets a free one`() {
        assertEquals(listOf("화자 2", "화자 4", "화자 3"), names("speaker_3", "speaker_4", "speaker_5", aliases = mapOf("speaker_3" to "화자 2")))
        assertEquals("written without the space", listOf("화자2", "화자 3"), names("speaker_1", "speaker_2", aliases = mapOf("speaker_1" to "화자2")))
        assertEquals("the free one is not written either", listOf("화자 2", "화자 5", "화자 4"), names("speaker_1", "speaker_2", "speaker_3", aliases = mapOf("speaker_1" to "화자 2", "speaker_3" to "화자 4")))
        assertEquals("joined on purpose", listOf("화자 2", "화자 2", "화자 3"), names("speaker_1", "speaker_2", "speaker_3", aliases = mapOf("speaker_1" to "화자 2", "speaker_2" to "화자 2")))
        assertEquals("their own number", listOf("화자 1", "화자 2"), names("speaker_1", "speaker_2", aliases = mapOf("speaker_1" to "화자 1")))
        val all = SpeakerLabels.names(listOf("speaker_3", "speaker_4"), mapOf("speaker_3" to "화자 2"))
        assertEquals("the AI can still be asked for names", mapOf("화자 3" to "speaker_4"), SpeakerLabels.requested(listOf("speaker_3", "speaker_4"), all, setOf("speaker_3"), true))
    }

    @Test fun `every place calls the speakers the same`() {
        val t = said("speaker_3", "speaker_4", "speaker_5", "speaker_4", "speaker_5")
        val edits = listOf(TranscriptEditEntity(1, 3, null, "speaker_6", 1), TranscriptEditEntity(1, 4, "고침", null, 1))
        val eff = EffectiveTranscript.build(t, edits)
        val stored = mapOf("speaker_5" to "나")
        val names = EffectiveTranscript.names(eff, stored)
        val want = listOf("화자 1", "화자 2", "나", "화자 4", "나")
        assertEquals("chips, utterances, sheet", want, eff.map { SpeakerLabels.display(it.speaker, names) })
        assertEquals("the menu's new speaker", "화자 5", SpeakerLabels.names(EffectiveTranscript.ids(eff) + SpeakerIds.next(names.keys), names).values.last())

        fun found(text: String) = Regex("(화자 \\d+|나)(?=[\\]:·* ]|\$)").findAll(text).map { it.value }.toList()
        for ((where, text) in listOf(
            "summary, question, PC" to EffectiveTranscript.format(eff, stored), "asked with names" to EffectiveTranscript.format(eff, names, numbered = true),
            "SRT" to SrtFormatter.build(t, eff, names)!!,
        )) assertEquals(where, want, found(text))
        val input = ExportInput("제목", 0, 1, null, null, EffectiveTranscript.toTranscript(t, eff), names, utterances = eff)
        val o = ExportOptions(scope = ExportScope.TRANSCRIPT)
        for ((where, text) in listOf("markdown" to ExportFormatter.markdown(input, o), "copy" to ExportFormatter.plainText(input, o), "PDF" to PdfLayout.blocks(input, o).joinToString("\n")))
            for (n in want.distinct()) assertTrue("$where has $n: $text", n in text)
        for (text in listOf(ExportFormatter.markdown(input, o), ExportFormatter.plainText(input, o), PdfLayout.blocks(input, o).toString())) assertTrue(text, "화자 3" !in text && "화자 6" !in text)
        val doc = CrossDoc(RecordingEntity(id = 1, mediaUri = "", displayName = "a", source = io.github.stopthinkingman.kirok.data.model.RecordingSource.VOICE, sizeBytes = 1, durationMs = 1, dateAddedSec = 1, state = io.github.stopthinkingman.kirok.data.model.RecordingState.DONE), eff, names, null)
        assertEquals("question about all", want.take(2), found(CrossAsk.excerpt(doc, listOf("말0")).first).take(2))
    }

    /** One place decides; a call of its own with other labels would count differently. */
    @Test fun `nobody else makes the names of a recording`() {
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val users = root.walk().filter { it.extension == "kt" && "SpeakerLabels.names(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("EffectiveTranscript.kt", "TranscriptFormatter.kt", "DetailScreen.kt"), users)
    }

    // ---- colors

    @Test fun `without a second separation the colors go by appearance`() {
        assertEquals(mapOf("speaker_2" to 0, "speaker_1" to 1), said("speaker_2", "speaker_1").let { it.colorsOf(it.speakers) })
        assertTrue("old transcripts are written as before", "colors" !in Json.encodeToString(Transcript.serializer(), said("speaker_1")))
        assertNull(Json.decodeFromString(Transcript.serializer(), """{"text":"t"}""").colors)
    }

    @Test fun `who was there before keeps the color, a new one takes a free one`() {
        val old = said("speaker_1", "speaker_1", "speaker_2", "speaker_2", "speaker_1")
        val new = said("speaker_3", "speaker_4", "speaker_5", "speaker_5", "speaker_3")
        val colors = DiarizeApply.colors(old, new)
        assertEquals(mapOf("speaker_3" to 0, "speaker_4" to 2, "speaker_5" to 1), colors)
        val stored = Json.decodeFromString(Transcript.serializer(), Json.encodeToString(Transcript.serializer(), new.copy(colors = colors)))
        assertEquals(colors, stored.colorsOf(stored.speakers))
        assertEquals("one more by hand", 3, stored.colorsOf(stored.speakers + "speaker_6")["speaker_6"])
        val third = said("speaker_6", "speaker_6", "speaker_7", "speaker_7", "speaker_6")
        assertEquals("and once more", mapOf("speaker_6" to 0, "speaker_7" to 1), DiarizeApply.colors(stored, third))
    }

    @Test fun `two who were one get two colors`() {
        val colors = DiarizeApply.colors(said("speaker_1", "speaker_1", "speaker_1"), said("speaker_2", "speaker_3", "speaker_3"))
        assertEquals(mapOf("speaker_2" to 1, "speaker_3" to 0), colors)
    }
}
