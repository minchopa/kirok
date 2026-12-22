package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.search.FindRules
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FindRulesTest {
    private fun u(n: Int, text: String) = EffectiveUtterance(
        n = n, speaker = "spk", originalSpeaker = "spk", startMs = n * 1000L, endMs = n * 1000L + 500,
        wordStart = n * 10, wordEnd = n * 10 + 2, text = text, originalText = text, textEdited = false, speakerEdited = false,
    )

    @Test fun emptyQueryHasNoMatchesAndDisabledNavigation() {
        val empty = FindRules.find(listOf(u(0, "견적서 회의")), "   ")
        assertTrue(empty.isEmpty)
        assertEquals(0, empty.total)
        assertTrue(empty.rangesAt(0).isEmpty())
        assertNull(FindRules.prevIndex(null, 0))
        assertNull(FindRules.nextIndex(null, 0))
        assertNull(FindRules.prevIndex(0, 1))
        assertNull(FindRules.nextIndex(0, 1))
    }

    @Test fun countsOccurrencesCaseInsensitiveAndMergesHighlightRanges() {
        val list = listOf(u(0, "Alpha alpha 회의"), u(1, "다른 말"), u(2, "ALPHA"))
        val r = FindRules.find(list, "alpha")
        assertEquals(3, r.total)
        assertEquals(listOf(FindRules.Hit(0, 0..4), FindRules.Hit(0, 6..10), FindRules.Hit(2, 0..4)), r.hits)
        assertEquals(listOf(0..4, 6..10), r.rangesAt(0))
        assertEquals(listOf(0..4), r.rangesAt(2))
        assertTrue(r.rangesAt(1).isEmpty())

        val multi = FindRules.find(listOf(u(0, "회의록")), "회의 의")
        assertEquals(2, multi.total)
        assertEquals(listOf(0..1), multi.rangesAt(0))
        assertEquals(listOf(FindRules.Hit(0, 0..1), FindRules.Hit(0, 1..1)), multi.hits)
    }

    @Test fun prevNextDoNotWrapAtEnds() {
        assertEquals(0, FindRules.prevIndex(1, 3))
        assertEquals(1, FindRules.nextIndex(0, 3))
        assertNull(FindRules.prevIndex(0, 3))
        assertNull(FindRules.nextIndex(2, 3))
        assertNull(FindRules.prevIndex(null, 3))
        assertEquals(0, FindRules.nextIndex(null, 3))
        assertEquals(2, FindRules.prevIndex(9, 3))
        assertFalse(FindRules.nextIndex(2, 3) == 0)
    }

    @Test fun currentMatchIsItsOrdinalInsideTheUtterance() {
        val list = listOf(u(0, "밤 10시 10분"), u(1, "다른 말"), u(2, "10 그리고 10 또 10"))
        val r = FindRules.find(list, "10")
        assertEquals(5, r.total)
        assertNull(FindRules.current(r, null))
        assertNull(FindRules.current(r, 5))
        assertEquals(FindRules.Current(0, 0), FindRules.current(r, 0))
        assertEquals(FindRules.Current(0, 1), FindRules.current(r, 1))
        assertEquals(FindRules.Current(2, 0), FindRules.current(r, 2))
        assertEquals(FindRules.Current(2, 2), FindRules.current(r, 4))
        // Next / previous inside one utterance moves the current range, not just the counter.
        val c = FindRules.current(r, 3)!!
        assertEquals(7..8, FindRules.currentRangeInText(list[c.utterance].text, "10", c.ordinal))
        assertEquals(0..1, FindRules.currentRangeInText(list[2].text, "10", 0))
        assertEquals(12..13, FindRules.currentRangeInText(list[2].text, "10", 2))
        // Rendered word rows may differ (punctuation): the range is found again there; fewer matches → none.
        assertEquals(3..4, FindRules.currentRangeInText("밤, 10 시", "10", 0))
        assertNull(FindRules.currentRangeInText("밤 시", "10", 0))
        assertNull(FindRules.currentRangeInText("10", "10", -1))
    }

    @Test fun findBarKeepsTheQueryFieldReadableWhenNarrow() {
        // Controls (count, ‹, ›, 닫기) have fixed widths; the field gets the rest or its own row.
        for (w in listOf(280, 300, 320, 360, 411, 600, 840)) {
            assertTrue("width $w", io.github.stopthinkingman.kirok.ui.detail.FindBarLayout.fieldWidthDp(w) >= 120)
        }
        assertTrue(io.github.stopthinkingman.kirok.ui.detail.FindBarLayout.twoRows(320))
        assertFalse(io.github.stopthinkingman.kirok.ui.detail.FindBarLayout.twoRows(600))
    }
}
