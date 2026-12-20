package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.moments.MomentRules
import io.github.stopthinkingman.kirok.data.moments.MomentRules.Filter
import io.github.stopthinkingman.kirok.data.moments.MomentRules.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MomentRulesTest {
    @Test
    fun kindIsDecidedByFields() {
        assertEquals(Kind.MARK, MomentRules.kind(null, null))
        assertEquals(Kind.MARK, MomentRules.kind("   ", null))
        assertEquals(Kind.MEMO, MomentRules.kind("메모", null))
        assertEquals(Kind.PHOTO, MomentRules.kind("사진 메모", "1/p.jpg"))
        assertEquals(Kind.PHOTO, MomentRules.kind(null, "1/p.jpg"))
    }

    @Test
    fun countsIncludeAllAndEmptyList() {
        assertEquals(mapOf(Filter.ALL to 0, Filter.MARK to 0, Filter.MEMO to 0, Filter.PHOTO to 0), MomentRules.counts(emptyList()))
        val kinds = listOf(Kind.MARK, Kind.MARK, Kind.MEMO, Kind.PHOTO, Kind.PHOTO, Kind.PHOTO)
        assertEquals(mapOf(Filter.ALL to 6, Filter.MARK to 2, Filter.MEMO to 1, Filter.PHOTO to 3), MomentRules.counts(kinds))
        assertEquals(MomentRules.DirectCounts(memo = 1, mark = 5), MomentRules.directCounts(kinds, hasNote = false))
        assertEquals(MomentRules.DirectCounts(memo = 2, mark = 5), MomentRules.directCounts(kinds, hasNote = true))
    }

    @Test
    fun prevAndNextKeepAdjacentMomentsWithinOneAndHalfSeconds() {
        val times = listOf(10_000L, 10_500L, 20_000L)
        assertEquals(1, MomentRules.prevIndex(times, 20_000L))
        assertEquals(1, MomentRules.nextIndex(times, 10_000L))
        assertEquals(0, MomentRules.prevIndex(times, 10_500L))
        assertEquals(2, MomentRules.nextIndex(times, 10_500L))
        assertNull(MomentRules.prevIndex(times, 5_000L))
        assertEquals(0, MomentRules.nextIndex(times, 5_000L))
        assertEquals(1, MomentRules.prevIndex(times, 30_000L))
        assertNull(MomentRules.nextIndex(times, 30_000L))
        assertNull(MomentRules.prevIndex(emptyList(), 100_000L))
        assertNull(MomentRules.nextIndex(emptyList(), 0L))
    }

    @Test
    fun duplicateZeroGapTimestampsAreNotSkippedWithNavigationIndex() {
        val times = listOf(5_000L, 5_000L, 5_000L, 10_000L)
        assertEquals(2, MomentRules.prevIndex(times, 10_000L))
        assertEquals(1, MomentRules.nextIndex(times, 5_000L, currentIndex = 0))
        assertEquals(0, MomentRules.prevIndex(times, 10_000L, currentIndex = 1))
        assertEquals(2, MomentRules.prevIndex(times, 5_000L, currentIndex = 3))
        assertEquals(3, MomentRules.nextIndex(times, 5_000L, currentIndex = 2))
    }

    @Test
    fun utteranceLookupHandlesMissingAndBoundaries() {
        assertNull(MomentRules.utteranceIndexAt(emptyList(), 5_000L))
        val starts = listOf(0L, 1_000L, 2_500L)
        assertNull(MomentRules.utteranceIndexAt(starts, -1L))
        assertEquals(0, MomentRules.utteranceIndexAt(starts, 0L))
        assertEquals(1, MomentRules.utteranceIndexAt(starts, 1_000L))
        assertEquals(1, MomentRules.utteranceIndexAt(starts, 2_499L))
        assertEquals(2, MomentRules.utteranceIndexAt(starts, 9_000L))
        val many = (0 until 1000).map { it * 1000L }
        assertEquals(0, MomentRules.utteranceIndexAt(many, 0L))
        assertEquals(500, MomentRules.utteranceIndexAt(many, 500_999L))
        assertEquals(999, MomentRules.utteranceIndexAt(many, 999_000L))
        assertNull(MomentRules.utteranceIndexAt(many, -1L))
    }

    @Test
    fun firstLineTrimsCollapsesAndCutsAt80() {
        assertNull(MomentRules.firstLine(null, null))
        assertNull(MomentRules.firstLine(" \n  ", ""))
        assertEquals("첫 줄", MomentRules.firstLine("  첫   줄  \n둘째 줄", null))
        assertEquals("사진 글자", MomentRules.firstLine("  \n", "사진   글자\n둘째"))
        val exact = "가".repeat(80)
        assertEquals(exact, MomentRules.firstLine(exact, null))
        val long = "가".repeat(81)
        assertEquals("가".repeat(79) + "…", MomentRules.firstLine(long, null))
        assertEquals(80, MomentRules.firstLine("가".repeat(120), null)!!.length)
    }
}
