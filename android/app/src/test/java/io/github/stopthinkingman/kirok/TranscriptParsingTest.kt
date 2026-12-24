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

    private fun fixture(name: String): kotlinx.serialization.json.JsonObject {
        val root = Json.parseToJsonElement(checkNotNull(javaClass.getResource("/gemini/$name")).readText()).jsonObject
        assertEquals("문서 기준 합성, 실 응답 미검증", (root["_note"] as JsonPrimitive).content)
        return root
    }

    @Test
    fun documentedResponses() {
        // file to (speakers in order, words)
        val expected = mapOf(
            "nested_colon.json" to (listOf("spk:0", "spk:1") to 5),
            "nested_underscore.json" to (listOf("spk_1", "spk_2") to 5),
            "index_only.json" to (listOf("spk:0", "spk:1") to 6),
            "no_speaker.json" to (emptyList<String>() to 5),
        )
        for ((name, want) in expected) {
            val t = TranscriptResponseParser.parse(fixture(name))
            assertEquals(name, want.first, t.speakers)
            assertEquals(name, want.first.isNotEmpty(), t.diarized)
            assertEquals(name, want.second, t.words.size)
            assertEquals("$name: every word is there", t.text.split(" "), t.words.map { it.text })
            assertEquals(name, 100L to 500L, t.words[0].startMs to t.words[0].endMs)
            assertEquals(name, maxOf(1, want.first.size), t.utterances().size)
            if (t.diarized) assertEquals(name, listOf("화자 1", "화자 2"), SpeakerLabels.names(t.speakers, emptyMap()).values.toList())
        }
    }

    private fun cut(text: String, start: Any?, end: Any?): String? {
        val index = listOfNotNull(start?.let { "\"start_index\":$it" }, end?.let { "\"end_index\":$it" }).joinToString("") { ",$it" }
        val t = parse("""{"steps":[{"content":[{"text":${JsonPrimitive(text)},"annotations":[{"type":"word_info","start_offset":"1s","end_offset":"2s"$index}]}]}]}""")
        assertEquals(text.trim(), t.text)
        return t.words.singleOrNull()?.text
    }

    @Test
    fun indexesAreUtf8BytesAndNeverBreakACharacter() {
        val text = "가나 😀 ab" // 가 0-3, 나 3-6, space, 😀 7-11, space, a 12, b 13
        assertEquals("가나", cut(text, 0, 6))
        assertEquals("가나", cut(text, null, 6))
        assertEquals("나", cut(text, 3, 6))
        assertEquals("😀", cut(text, 7, 11))
        assertEquals("ab", cut(text, 12, 14))
        assertEquals("string numbers", "ab", cut(text, "\"12\"", "\"14\""))
        // Inside a character: both ends move to its start, so two neighbours share the boundary and lose nothing.
        for (mid in 4..5) assertEquals("가" to "나", cut(text, 0, mid) to cut(text, mid, 6))
        for (mid in 8..10) assertEquals("가나" to "😀 ab", cut(text, 0, mid) to cut(text, mid, 14))
        // Out of range.
        assertEquals("ab", cut(text, 12, 9_999))
        assertEquals("가", cut(text, -5, 3))
        assertEquals("ab", cut(text, 12, Long.MAX_VALUE))
        for ((s, e) in listOf<Pair<Any?, Any?>>(14 to 20, 99 to 120, 6 to 3, 3 to 3, 0 to 0, 0 to -1, 6 to 7, 0 to null, null to null, "\"x\"" to "\"y\"", 1.5 to 2.5))
            assertNull("$s..$e", cut(text, s, e))
        assertNull(cut("", 0, 5))
        // Every pair of offsets, in and around the text: no crash and no broken character.
        for (s in -2..16) for (e in -2..16) cut(text, s, e)?.let { assertTrue("$s..$e: $it", it in text && '\uFFFD' !in it) }
    }

    @Test
    fun textWinsOverIndexesAndTopLevelAnnotationsUseTheOutputText() {
        val t = parse("""{"output_text":"하나 둘","annotations":[
            {"type":"word_info","text":"셋","start_offset":"0s","end_offset":"1s","start_index":0,"end_index":6},
            {"type":"word_info","start_offset":"1s","end_offset":"2s","start_index":7,"end_index":10}]}""")
        assertEquals(listOf("셋", "둘"), t.words.map { it.text })
    }

    /** Names, edits and voice links are stored under the label as Gemini wrote it, never under what is shown. */
    @Test
    fun theLabelIsKeptAsItCame() {
        for (label in listOf("spk:0", "spk_0", "spk0", "speaker_1", "1")) {
            val t = parse("""{"steps":[{"content":[{"text":"네","annotations":[{"type":"word_info","text":"네","start_offset":"0s","end_offset":"1s","speaker":"$label"}]}]}]}""")
            assertEquals(listOf(label), t.speakers)
            assertEquals(label, t.utterances().single().speaker)
            assertEquals("화자 1", SpeakerLabels.display(label))
            assertEquals("[00:00] 나래: 네", TranscriptFormatter.format(t, mapOf(label to "나래")))
            assertEquals(mapOf(label to "나래"), SpeakerLabels.names(t.speakers, mapOf(label to "나래")))
        }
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

    @Test
    fun theSameTranscriptInTwoPlacesIsReadOnce() {
        val content = """[{"type":"text","text":"네 여보세요","annotations":[
            {"word_info":{"text":"네","start_offset":"0.5s","end_offset":"1s","speaker":"speaker_1"}},
            {"word_info":{"text":"여보세요","start_offset":"1.2s","end_offset":"2s","speaker":"speaker_2"}}]}]"""
        for (body in listOf(
            """{"outputs":$content,"steps":[{"content":$content}]}""", """{"outputs":[{"content":$content}],"steps":[{"content":$content}]}""",
            """{"outputs":[{"type":"text","text":"네 여보세요"}],"steps":[{"content":$content}]}""",
        )) {
            val t = parse(body)
            assertEquals(body, listOf("네", "여보세요"), t.words.map { it.text })
            assertEquals(body, "네 여보세요", t.text)
        }
        // Different words in two places are parts of one transcript, and so are several steps.
        fun one(w: String, at: Int) = """[{"type":"text","text":"$w","annotations":[{"word_info":{"text":"$w","start_offset":"${at}s","end_offset":"${at + 1}s"}}]}]"""
        val parts = parse("""{"outputs":${one("네", 1)},"steps":[{"content":${one("여보세요", 3)}}]}""")
        assertEquals(listOf("네", "여보세요") to "네\n여보세요", parts.words.map { it.text } to parts.text)
        assertEquals(4, parse("""{"steps":[{"content":$content},{"content":$content}]}""").words.size)
    }
}
