package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.FtsQuery
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.gemini.TranscriptResponseParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptParsingTest {
    private fun parse(s: String) = TranscriptResponseParser.parse(Json.parseToJsonElement(s).jsonObject)

    @Test
    fun stepsContentAnnotations() {
        val t = parse(
            """{"status":"completed","steps":[{"content":[{"type":"text","text":"네 여보세요 네",
               "annotations":[
                 {"word_info":{"text":"네","start_offset":{"seconds":"0","nanos":500000000},"end_offset":{"seconds":1},"speaker":"speaker_1"}},
                 {"word_info":{"text":"여보세요","start_offset":"1.2s","end_offset":"2s","speaker":"speaker_1"}},
                 {"word_info":{"text":"네","start_offset":"3s","end_offset":"3.4s","speaker":"speaker_2"}}
               ]}]}]}""",
        )
        assertEquals("네 여보세요 네", t.text)
        assertEquals(listOf(500L, 1200L, 3000L), t.words.map { it.startMs })
        assertTrue(t.diarized)
        val u = t.utterances()
        assertEquals(2, u.size)
        assertEquals("네 여보세요", u[0].text)
        assertEquals("speaker_1", u[0].speaker)
        assertEquals(0 until 2, u[0].wordStart until u[0].wordEnd)
        assertEquals("화자 1", SpeakerLabels.display("speaker_1"))
        assertEquals("김팀장", SpeakerLabels.display("speaker_1", mapOf("speaker_1" to "김팀장")))
    }

    @Test
    fun outputTextWinsAndFlatAnnotationsWithoutSpeaker() {
        val t = parse(
            """{"output_text":"긴 강의 전사","outputs":[{"text":"ignored","annotations":[
                 {"text":"긴","start_time":"00:00:01.000","end_time":"00:00:01.500"},
                 {"word":"강의","start":2,"end":2.5}]}]}""",
        )
        assertEquals("긴 강의 전사", t.text)
        assertEquals(listOf(1000L, 2000L), t.words.map { it.startMs })
        assertFalse(t.diarized)
        assertNull(t.words[0].speaker)
    }

    @Test
    fun textFromWordsWhenNoText() {
        val t = parse("""{"outputs":[{"annotations":[{"word_info":{"text":"안녕","start_offset":"0s","end_offset":"1s","speaker":1}}]}]}""")
        assertEquals("안녕", t.text)
        assertEquals("1", t.words.single().speaker)
    }

    @Test
    fun offsets() {
        assertEquals(1500L, TranscriptResponseParser.offsetMs(JsonPrimitive("1.5s")))
        assertEquals(250L, TranscriptResponseParser.offsetMs(JsonPrimitive("250ms")))
        assertEquals(2000L, TranscriptResponseParser.offsetMs(JsonPrimitive(2)))
        assertEquals(61_000L, TranscriptResponseParser.offsetMs(JsonPrimitive("1:01")))
    }

    @Test
    fun formatterAppliesAliases() {
        val t = Transcript(
            "x",
            listOf(
                TranscriptWord("안녕하세요", 0, 800, "1"),
                TranscriptWord("네", 65_000, 65_500, "2"),
            ),
        )
        assertEquals("[00:00] 김팀장: 안녕하세요\n[01:05] 화자 2: 네", TranscriptFormatter.format(t, mapOf("1" to "김팀장")))
        assertEquals("1:00:00", TranscriptFormatter.timestamp(3_600_000))
    }

    @Test
    fun ftsQuerySanitizesInput() {
        assertEquals("\"회의*\" \"김팀장*\"", FtsQuery.build("  회의  \"김팀장*\" "))
        assertNull(FtsQuery.build(" * - "))
    }
}
