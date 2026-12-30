package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportMoment
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.export.PdfBlock
import io.github.stopthinkingman.kirok.data.export.PdfLayout
import io.github.stopthinkingman.kirok.data.export.SrtFormatter
import io.github.stopthinkingman.kirok.data.model.CallSection
import io.github.stopthinkingman.kirok.data.model.EvidenceRef
import io.github.stopthinkingman.kirok.data.model.MemoSection
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** §6.10 export extensions (2-5): SRT rules, clean copy, Markdown options & summary choice, PDF blocks/pagination. */
class ExportV3Test {
    private val utc = ZoneOffset.UTC
    private val t = Transcript(
        text = "",
        words = listOf(
            TranscriptWord("안녕하세요", 0, 800, "1"),
            TranscriptWord("네", 2_000, 2_300, "2"),
            // long run of speaker 1: 0.5 s words for 10 s → split by the 6 s rule
            *Array(20) { i -> TranscriptWord("단어$i", 3_000L + i * 500, 3_000L + i * 500 + 450, "1") },
            TranscriptWord("--> 화살표", 30_000, 31_000, "2"),
        ),
        diarized = true,
    )
    private val call = SummaryResult(
        title = "통화", type = RecordingType.CALL, summary = "견적서를 금요일까지 보낸다.",
        call = CallSection(counterpart = "김팀장", promises = listOf("금요일 견적서"), myTodos = listOf("견적서 작성")),
        evidence = listOf(EvidenceRef("commitments", 0, u = listOf(2)), EvidenceRef("summary", 0, u = listOf(0))),
    )
    private val memo = SummaryResult(title = "메모", type = RecordingType.MEMO, summary = "메모 요약", memo = MemoSection(ideas = listOf("아이디어 하나")))

    private fun input(edits: List<TranscriptEditEntity> = emptyList()): ExportInput {
        val eff = EffectiveTranscript.build(t, edits)
        return ExportInput(
            title = "김팀장과의 통화", recordedAtMs = 0, durationMs = 31_000, typeLabel = "통화", summary = call,
            transcript = EffectiveTranscript.toTranscript(t, eff), aliases = mapOf("1" to "나", "2" to "김팀장"),
            utterances = eff,
            moments = listOf(ExportMoment(3_000, "단가 확인"), ExportMoment(12_000, null, "p1.jpg")),
        )
    }

    @Test fun `srt - numbered, start before end, no overlap, 6 s split, arrow removed, speaker prefix`() {
        val i = input()
        val srt = SrtFormatter.build(t, i.utterances, i.aliases)!!
        val cues = SrtFormatter.parse(srt)
        assertNotNull("valid SRT", cues)
        cues!!
        assertEquals((1..cues.size).toList(), cues.map { it.index })
        assertTrue(cues.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
        assertTrue(cues.all { it.endMs - it.startMs <= SrtFormatter.MAX_CUE_MS })
        assertEquals("[나] 안녕하세요", cues[0].text)
        assertEquals("00:00:00,000 --> 00:00:00,800", srt.lines()[1])
        assertTrue(cues.size >= 5) // utterance of 20 words split
        assertEquals("[김팀장] → 화살표", cues.last().text)
        assertFalse(srt.contains("--> 화"))
        assertNull(SrtFormatter.build(Transcript("본문만"), EffectiveTranscript.build(Transcript("본문만"), emptyList()), emptyMap()))
    }

    @Test fun `srt - corrected utterance is one cue over its span, overlaps are cut at the next start`() {
        val edit = TranscriptEditEntity(1, 2, "고친 긴 발화", null)
        val i = input(listOf(edit))
        val cues = SrtFormatter.parse(SrtFormatter.build(t, i.utterances, i.aliases, speakerNames = false)!!)!!
        val fixed = cues.single { it.text == "고친 긴 발화" }
        assertEquals(3_000L, fixed.startMs)
        assertEquals(12_950L, fixed.endMs)
        // A cue list with overlapping raw times is still valid after the cut.
        val overlap = Transcript("", listOf(TranscriptWord("a", 0, 5_000, "1"), TranscriptWord("b", 1_000, 2_000, "2")))
        val c2 = SrtFormatter.parse(SrtFormatter.build(overlap, EffectiveTranscript.build(overlap, emptyList()), emptyMap())!!)!!
        assertEquals(1_000L, c2[0].endMs)
        assertEquals("00:01:02,005", SrtFormatter.time(62_005))
    }

    @Test fun `clean copy has no symbols, timestamps or speaker labels`() {
        val c = ExportFormatter.clean(input(), ExportOptions(scope = ExportScope.ALL))
        assertTrue(c.startsWith("김팀장과의 통화\n\n견적서를 금요일까지 보낸다.\n"))
        assertTrue(c.contains("약속한 것\n• 금요일 견적서\n"))
        assertFalse(c.contains("#") || c.contains("[00:") || c.contains("**") || c.contains("나:") || c.contains("- ["))
        assertTrue(c.contains("\n안녕하세요\n"))
    }

    @Test fun `markdown - summary choice all, moments with photo, evidence times, polished transcript`() {
        val base = input()
        val i = base.copy(summaries = listOf("통화" to call, "메모" to memo), polished = mapOf(base.utterances[2].wordStart to "정리된 문장"))
        val md = ExportFormatter.markdown(i, ExportOptions(includeMoments = true, polished = true), utc)
        assertTrue(md.contains("## 요약 · 통화\n\n견적서를 금요일까지 보낸다. (▶ 00:00)"))
        assertTrue(md.contains("- 금요일 견적서 (▶ 00:03)"))
        assertTrue(md.contains("## 요약 · 메모\n\n메모 요약"))
        assertTrue(md.contains("## 표시·메모\n\n- [00:03] 단가 확인\n- [00:12] 사진\n  ![](p1.jpg)"))
        assertTrue(md.contains("## 전사문 (정리본)"))
        assertTrue(md.contains("**나** [00:03] 정리된 문장"))
        // Defaults keep the v2 shape: no moments, no polished, single "## 요약".
        val plain = ExportFormatter.markdown(base, ExportOptions(), utc)
        assertTrue(plain.contains("\n## 요약\n"))
        assertFalse(plain.contains("표시·메모") || plain.contains("정리본"))
    }

    @Test fun `pdf blocks carry title, checkboxes, speakers and photos`() {
        val blocks = PdfLayout.blocks(input().copy(summaries = listOf("통화" to call)), ExportOptions(includeMoments = true), utc)
        assertEquals(PdfBlock.Kind.TITLE, blocks[0].kind)
        assertTrue(blocks.any { it.kind == PdfBlock.Kind.TODO && it.text == "견적서 작성" })
        assertTrue(blocks.any { it.kind == PdfBlock.Kind.SPEAKER && it.text == "김팀장  00:02" })
        assertTrue(blocks.any { it.kind == PdfBlock.Kind.IMAGE && it.photoPath == "p1.jpg" })
        assertTrue(blocks.any { it.kind == PdfBlock.Kind.HEADING && it.text == "요약 · 통화" })
    }

    @Test fun `pdf pagination splits blocks across pages, gives tall images a page, caps at 200 pages`() {
        val line = 14f
        val pages = PdfLayout.paginate(listOf(List(30) { line }, List(40) { line }), pageHeight = 700f, gap = 6f)
        // 30 + 40 lines of 14pt with a 6pt gap = 986pt → two pages, the second block continues on page 2.
        assertEquals(2, pages.pageCount)
        val second = pages.placements.filter { it.block == 1 }
        assertEquals(listOf(0, 1), second.map { it.page })
        assertEquals(40, second.sumOf { it.lineEnd - it.lineStart })
        assertTrue(pages.placements.filter { it.page == 0 }.all { pl -> pl.y + (pl.lineEnd - pl.lineStart) * line <= 700f })
        val tall = PdfLayout.paginate(listOf(listOf(10f), listOf(900f), listOf(10f)), pageHeight = 700f)
        assertEquals(listOf(0, 1, 2), tall.placements.map { it.page })
        val huge = PdfLayout.paginate(List(5000) { List(10) { line } }, pageHeight = 700f)
        assertTrue(huge.truncated)
        assertEquals(PdfLayout.MAX_PAGES, huge.pageCount)
        // ~100 pages of Korean transcript stay well under the cap.
        val hundred = PdfLayout.paginate(List(2400) { List(2) { line } }, pageHeight = PdfLayout.contentHeight)
        assertFalse(hundred.truncated)
        assertTrue(hundred.pageCount in 80..140)
    }

    private fun corrected(vararg e: TranscriptEditEntity): ExportInput {
        val t = Transcript("안녕 하세요 네 알겠습니다", listOf(
            TranscriptWord("안녕", 0, 500, "speaker_1"), TranscriptWord("하세요", 500, 1_000, "speaker_1"),
            TranscriptWord("네", 2_000, 2_500, "speaker_2"), TranscriptWord("알겠습니다", 2_500, 3_000, "speaker_2"),
        ), diarized = true)
        val eff = EffectiveTranscript.build(t, e.toList())
        // As the detail screen hands it over.
        return ExportInput("통화", null, 3_000, null, null, EffectiveTranscript.toTranscript(t, eff), utterances = eff)
    }

    @Test fun subtitlesAfterACorrectedUtteranceStayInPlace() {
        for ((edit, texts) in listOf(
            TranscriptEditEntity(1, 0, "안녕하세요!", null) to listOf("안녕하세요!", "네 알겠습니다"),
            TranscriptEditEntity(1, 2, "넵", null) to listOf("안녕 하세요", "넵"),
            TranscriptEditEntity(1, 2, null, "speaker_1") to listOf("안녕 하세요", "네 알겠습니다"),
        )) {
            val i = corrected(edit)
            val cues = SrtFormatter.parse(SrtFormatter.build(i.transcript!!, i.utterances, i.aliases, speakerNames = false)!!)!!
            assertEquals(texts, cues.map { it.text })
            assertEquals(listOf(0L, 2_000L), cues.map { it.startMs })
        }
    }

    @Test fun anUtteranceGivenToAnotherSpeakerStaysALineOfItsOwn() {
        val i = corrected(TranscriptEditEntity(1, 2, null, "speaker_1"))
        val o = ExportOptions(scope = ExportScope.TRANSCRIPT)
        for (text in listOf(ExportFormatter.markdown(i, o), ExportFormatter.plainText(i, o)))
            assertEquals(listOf("안녕 하세요", "네 알겠습니다"), text.lines().filter { "[00:0" in it }.map { it.substringAfterLast("] ").substringAfter(": ") })
    }
}
