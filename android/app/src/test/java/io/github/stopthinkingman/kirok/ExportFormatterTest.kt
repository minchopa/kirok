package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.model.CallSection
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ExportFormatterTest {
    private val utc = ZoneOffset.UTC
    private val transcript = Transcript(
        text = "안녕하세요 네 금요일까지 보내드릴게요",
        words = listOf(
            TranscriptWord("안녕하세요", 0, 800, "1"),
            TranscriptWord("네", 2_000, 2_300, "2"),
            TranscriptWord("금요일까지", 192_000, 193_000, "1"),
            TranscriptWord("보내드릴게요", 193_000, 194_000, "1"),
        ),
        diarized = true,
    )
    private val input = ExportInput(
        title = "김팀장과의 통화",
        recordedAtMs = 1_734_184_920_000, // 2024-12-14 14:02 UTC
        durationMs = 751_000,
        typeLabel = "통화",
        summary = SummaryResult(
            title = "김팀장과의 통화", type = RecordingType.CALL, summary = "견적서를 금요일까지 보낸다.",
            keywords = listOf("견적"),
            call = CallSection(counterpart = "김팀장", purpose = "견적", promises = listOf("금요일 견적서"), myTodos = listOf("견적서 작성")),
        ),
        transcript = transcript,
        aliases = mapOf("1" to "나", "2" to "김팀장"),
        userNote = "다음엔 단가 확인",
        tags = listOf("업무"),
    )

    @Test
    fun markdownSnapshot() {
        val md = ExportFormatter.markdown(input, ExportOptions(includeNote = true), utc)
        assertEquals(
            """
            # 김팀장과의 통화

            2024년 12월 14일 14:02 · 12:31 · 통화
            #업무

            ## 요약

            견적서를 금요일까지 보낸다.

            ## 통화

            - 상대: 김팀장
            - 용건: 견적

            ## 약속한 것

            - 금요일 견적서

            ## 내 할 일

            - [ ] 견적서 작성

            #견적

            ## 내 메모

            다음엔 단가 확인

            ## 전사문

            **나** [00:00] 안녕하세요

            **김팀장** [00:02] 네

            **나** [03:12] 금요일까지 보내드릴게요
            """.trimIndent() + "\n",
            md,
        )
    }

    @Test
    fun optionsDropTimestampsSpeakersAndNote() {
        val md = ExportFormatter.markdown(input, ExportOptions(scope = ExportScope.TRANSCRIPT, timestamps = false, speakerNames = false), utc)
        assertTrue(md.contains("\n안녕하세요\n"))
        assertFalse(md.contains("[00:00]"))
        assertFalse(md.contains("**나**"))
        assertFalse(md.contains("## 요약"))
        assertFalse(md.contains("내 메모"))
        val summaryOnly = ExportFormatter.markdown(input, ExportOptions(scope = ExportScope.SUMMARY), utc)
        assertFalse(summaryOnly.contains("## 전사문"))
    }

    @Test
    fun plainTextAndMindmap() {
        val txt = ExportFormatter.plainText(input, ExportOptions(), utc)
        assertTrue(txt.startsWith("김팀장과의 통화\n2024년 12월 14일 14:02 · 12:31 · 통화\n\n견적서를 금요일까지 보낸다."))
        assertTrue(txt.contains("[03:12] 나: 금요일까지 보내드릴게요"))
        val mm = ExportFormatter.markdown(input, ExportOptions(scope = ExportScope.MINDMAP), utc)
        assertTrue(mm.contains("## 마인드맵\n\n- 김팀장과의 통화\n  - 핵심 요약\n    - 견적서를 금요일까지 보낸다."))
    }

    @Test
    fun manyRecordingsAreJoinedAndFileNamesSanitized() {
        val md = ExportFormatter.markdownMany(listOf(input, input.copy(title = "둘째")), ExportOptions(scope = ExportScope.SUMMARY), utc)
        assertEquals(2, Regex("^# ", RegexOption.MULTILINE).findAll(md).count())
        assertTrue(md.contains("\n---\n\n# 둘째"))
        assertEquals("a b c.md", ExportFormatter.fileName("a/b:c", "md"))
        assertEquals("녹음.png", ExportFormatter.fileName("  ", "png"))
    }
}
