package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.0 notes coverage (50-item notice) and frozen notes()/notesHash() outputs. */
class SummaryPlannerCoverageTest {
    private fun mark(tMs: Long) = MomentEntity(recordingId = 1, tMs = tMs, origin = "PLAYBACK")

    @Test fun zeroItems() {
        assertEquals(SummaryPlanner.NotesCoverage(0, 0), SummaryPlanner.notesCoverage(emptyList(), null))
        assertEquals(SummaryPlanner.NotesCoverage(0, 0), SummaryPlanner.notesCoverage(emptyList(), "   "))
    }

    @Test fun exactlyFiftyFits() {
        val ms = (1..50).map { mark(it * 1000L) }
        assertEquals(SummaryPlanner.NotesCoverage(50, 50), SummaryPlanner.notesCoverage(ms, null))
        assertEquals(50, SummaryPlanner.notes(ms, null).size)
    }

    @Test fun fiftyOneKeepFifty() {
        val ms = (1..51).map { mark(it * 1000L) }
        val cov = SummaryPlanner.notesCoverage(ms, null)
        assertTrue(cov.cutByCount)
        assertFalse(cov.cutByLength)
        assertEquals(SummaryPlanner.NotesCoverage(51, 50, cutByCount = true, cutByLength = false), cov)
        assertEquals("메모·표시 51개 중 앞의 50개만 요약에 반영돼요", SummaryPlanner.notesCoverageNotice(cov))
        assertEquals(50, SummaryPlanner.notes(ms, null).size)
    }

    @Test fun overEightThousandCharsCountsCutItems() {
        val big = (1..20).map { MomentEntity(recordingId = 1, tMs = it * 1000L, photoText = "p".repeat(500), origin = "PLAYBACK") }
        val cov = SummaryPlanner.notesCoverage(big, null)
        assertEquals(20, cov.total)
        assertTrue(cov.sent < cov.total)
        assertEquals(16, cov.sent)
        assertFalse(cov.cutByCount)
        assertTrue(cov.cutByLength)
        assertTrue(SummaryPlanner.notes(big, null).sumOf { it.text.length } <= SummaryPlanner.MAX_NOTES_TOTAL)
        assertTrue(SummaryPlanner.notesCoverageNotice(cov)!!.contains("길이 제한"))
        assertFalse(SummaryPlanner.notesCoverageNotice(cov)!!.contains("개수·길이"))
    }

    @Test fun bothCountAndLengthCutsAreDistinguished() {
        val many = (1..60).map { MomentEntity(recordingId = 1, tMs = it * 1000L, photoText = "p".repeat(500), origin = "PLAYBACK") }
        val cov = SummaryPlanner.notesCoverage(many, null)
        assertEquals(60, cov.total)
        assertEquals(16, cov.sent)
        assertTrue(cov.cutByCount)
        assertTrue(cov.cutByLength)
        assertTrue(SummaryPlanner.notesCoverageNotice(cov)!!.contains("개수·길이 제한"))
        assertNull(SummaryPlanner.notesCoverageNotice(SummaryPlanner.notesCoverage(emptyList(), null)))
    }

    @Test fun notesAndHashAreUnchangedForRepresentativeInputs() {
        val a = SummaryPlanner.notes(emptyList(), "전체 메모")
        val b = SummaryPlanner.notes(listOf(
            MomentEntity(id = 1, recordingId = 1, tMs = 65_000, text = "메모 하나", origin = "PLAYBACK"),
            MomentEntity(id = 2, recordingId = 1, tMs = 125_000, photoPath = "p.jpg", photoText = "사진 글자", origin = "PLAYBACK"),
            MomentEntity(id = 3, recordingId = 1, tMs = 3_725_000, origin = "LIVE"),
        ), "전체 메모")
        val c = SummaryPlanner.notes((1..55).map {
            MomentEntity(id = it.toLong(), recordingId = 1, tMs = it * 1000L, text = "메모$it", origin = "PLAYBACK")
        }, null)
        assertEquals("8b404a708f75fe51", SummaryPlanner.notesHash(a))
        assertEquals("d3bf499c05db32f2", SummaryPlanner.notesHash(b))
        assertEquals("e722da122a519c32", SummaryPlanner.notesHash(c))
        assertEquals(listOf("", "01:05", "02:05", "1:02:05"), b.map { it.t })
        assertEquals(listOf("note", "note", "photo", "mark"), b.map { it.kind })
        assertEquals(listOf("전체 메모", "메모 하나", "사진 글자", "표시"), b.map { it.text })
        assertEquals(50, c.size)
        assertEquals("00:01", c.first().t)
        assertEquals("00:50", c.last().t)
    }
}
