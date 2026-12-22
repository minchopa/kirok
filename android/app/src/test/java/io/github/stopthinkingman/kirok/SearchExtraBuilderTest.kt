package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.search.SearchExtraBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchExtraBuilderTest {
    @Test fun orderDedupTrimAndBlankMarkers() {
        val out = SearchExtraBuilder.build(
            otherSummaries = listOf(" 요약 하나 ", "메모 하나", "  "),
            moments = listOf(" 메모 하나 " to "사진 글자", null to "사진 글자", "   " to "   "),
            aliases = listOf("별명", "별명", ""),
            tags = listOf("태그", "메모 하나"),
        )
        assertEquals("별명\n태그\n메모 하나\n사진 글자\n요약 하나", out)
    }

    @Test fun emptyInputsReturnNull() {
        assertNull(SearchExtraBuilder.build(emptyList(), emptyList(), emptyList(), emptyList()))
        assertNull(SearchExtraBuilder.build(listOf("  "), listOf(null to "", " " to "  "), listOf(""), listOf("  ")))
    }

    @Test fun cutsAtTwentyThousandCharsStartingFromTheEnd() {
        val head = "머리말"
        val tail = "가".repeat(30_000)
        val out = SearchExtraBuilder.build(listOf(tail), emptyList(), listOf(head), emptyList())!!
        assertEquals(SearchExtraBuilder.MAX_CHARS, out.length)
        assertTrue(out.startsWith("$head\n"))
        assertTrue(out.endsWith("가"))
        assertEquals("나".repeat(SearchExtraBuilder.MAX_CHARS), SearchExtraBuilder.build(listOf("나".repeat(25_000)), emptyList(), emptyList(), emptyList()))
    }
}
