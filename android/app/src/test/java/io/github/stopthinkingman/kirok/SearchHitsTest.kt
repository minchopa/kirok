package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.search.HitField
import io.github.stopthinkingman.kirok.data.search.SearchHit
import io.github.stopthinkingman.kirok.data.search.SearchHits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchHitsTest {
    private fun find(
        tokens: List<String>,
        title: String? = null, displayName: String? = null, counterpart: String? = null,
        utterances: List<Pair<Long, String>> = emptyList(), timed: Boolean = true,
        summary: String? = null, note: String? = null, extra: String? = null,
    ): SearchHit? = SearchHits.find(tokens, title, displayName, counterpart, utterances, timed, summary, note, extra)

    @Test fun matchRangesIsCaseInsensitiveAndMergesOverlap() {
        assertEquals(listOf(0..4, 6..10), SearchHits.matchRanges("Alpha alpha", listOf("ALPHA")))
        assertEquals(listOf(0..1), SearchHits.matchRanges("회의", listOf("회의", "의")))
        assertEquals(emptyList<IntRange>(), SearchHits.matchRanges("텍스트", listOf("없음", " ")))
    }

    @Test fun priorityTranscriptSummaryNoteExtraTitle() {
        val transcript = listOf(1_000L to "회의에서 견적서를 확인합니다")
        assertEquals(HitField.TRANSCRIPT, find(listOf("견적서"), utterances = transcript, summary = "견적서", note = "견적서", extra = "견적서", title = "견적서")!!.field)
        assertEquals(HitField.SUMMARY, find(listOf("견적서"), utterances = listOf(1_000L to "다른 말"), summary = "견적서 요약", note = "견적서", extra = "견적서", title = "견적서")!!.field)
        assertEquals(HitField.NOTE, find(listOf("견적서"), summary = "다른 요약", note = "견적서 메모", extra = "견적서", title = "견적서")!!.field)
        assertEquals(HitField.MOMENT, find(listOf("견적서"), note = "다른 메모", extra = "견적서 표시", title = "견적서")!!.field)
        val titleHit = find(listOf("견적서"), title = "견적서 제목")!!
        assertEquals(HitField.TITLE, titleHit.field)
        assertEquals("", titleHit.snippet)
        assertTrue(titleHit.ranges.isEmpty())
        assertNull(titleHit.tMs)
        assertEquals(0, titleHit.moreCount)
        assertEquals(HitField.TITLE, find(listOf("상대"), counterpart = "상대 이름")!!.field)
        assertNull(find(listOf("없음"), title = "제목", utterances = transcript, summary = "요약", note = "메모", extra = "표시"))
    }

    @Test fun allTokenUtteranceWinsAndMoreCountCountsMatchingUtterances() {
        val utterances = listOf(
            10_000L to "견적서를 보냈어요",
            20_000L to "견적서 납기일은 금요일입니다",
            30_000L to "금요일까지 기다립니다",
        )
        val hit = find(listOf("견적서", "금요일"), utterances = utterances)!!
        assertEquals(HitField.TRANSCRIPT, hit.field)
        assertEquals(20_000L, hit.tMs)
        assertEquals(2, hit.moreCount)
        assertTrue(hit.snippet.contains("견적서"))
        assertTrue(hit.snippet.contains("금요일"))
        assertEquals(listOf("견적서", "금요일"), hit.ranges.map { hit.snippet.substring(it.first, it.last + 1) }.filter { it == "견적서" || it == "금요일" }.distinct())
    }

    @Test fun snippetBoundariesAndRelativeRanges() {
        val start = find(listOf("앞"), utterances = listOf(0L to "앞" + "가".repeat(80)))!!
        assertFalse(start.snippet.startsWith("…"))
        assertTrue(start.snippet.endsWith("…"))
        assertEquals("앞", start.snippet.substring(start.ranges.first().first, start.ranges.first().last + 1))

        val end = find(listOf("끝"), utterances = listOf(0L to "가".repeat(80) + "끝"))!!
        assertTrue(end.snippet.startsWith("…"))
        assertFalse(end.snippet.endsWith("…"))
        assertEquals("끝", end.snippet.substring(end.ranges.first().first, end.ranges.first().last + 1))

        val middle = find(listOf("가운데"), utterances = listOf(0L to "나".repeat(50) + "가운데" + "다".repeat(50)))!!
        assertTrue(middle.snippet.startsWith("…") && middle.snippet.endsWith("…"))
        assertTrue(middle.snippet.contains("가운데"))
        assertEquals("가운데", middle.snippet.substring(middle.ranges.first().first, middle.ranges.first().last + 1))

        val newline = find(listOf("줄"), utterances = listOf(0L to "첫줄\n둘째 줄"))!!
        assertFalse(newline.snippet.contains("\n"))
        assertTrue(newline.snippet.contains("둘째 줄"))
    }

    @Test fun untimedTranscriptHasNullTime() {
        val hit = find(listOf("견적"), utterances = listOf(0L to "견적서 전체 글"), timed = false)!!
        assertEquals(HitField.TRANSCRIPT, hit.field)
        assertNull(hit.tMs)
        assertTrue(hit.snippet.contains("견적서"))
    }
}
