package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.calendar.CalendarDraftRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class CalendarDraftRulesTest {
    @Test fun titleStripsOnlyTrailingOwnerDueParentheses() {
        assertEquals("보고서 쓰기", CalendarDraftRules.title("보고서 쓰기"))
        assertEquals("보고서 쓰기", CalendarDraftRules.title("보고서 쓰기 (담당: 담당자)"))
        assertEquals("견적서 발송", CalendarDraftRules.title("견적서 발송 (기한: 2026-12-25)"))
        assertEquals("회의 준비", CalendarDraftRules.title("회의 준비 (담당: 담당자, 기한: 다음 주 금요일)"))
        assertEquals("초안 (2차) 검토", CalendarDraftRules.title("초안 (2차) 검토 (기한: 금요일)"))
        assertEquals("보고서 제출", CalendarDraftRules.title("보고서 제출 (담당: 담당자(팀), 기한: 2026-12-25)"))
        assertEquals("발표 준비", CalendarDraftRules.title("발표 준비 (기한: 다음 주 금요일, 담당: 담당자(부))"))
        assertEquals("메모 (임시)", CalendarDraftRules.title("메모 (임시)"))
        assertEquals("첫 줄 둘째 줄", CalendarDraftRules.title("첫 줄\n둘째 줄 (기한: 내일)"))
        assertEquals("가".repeat(100), CalendarDraftRules.title("가".repeat(120)))
    }

    @Test fun dueHintReadsOnlyTrailingMeta() {
        assertNull(CalendarDraftRules.dueHint("보고서 쓰기"))
        assertNull(CalendarDraftRules.dueHint("보고서 쓰기 (담당: 담당자)"))
        assertEquals("다음 주 금요일", CalendarDraftRules.dueHint("회의 준비 (기한: 다음 주 금요일)"))
        assertEquals("금요일", CalendarDraftRules.dueHint("회의 준비 (담당: 담당자, 기한: 금요일)"))
        assertEquals("2026-12-25", CalendarDraftRules.dueHint("보고서 제출 (담당: 담당자(팀), 기한: 2026-12-25)"))
        assertEquals("다음 주 금요일", CalendarDraftRules.dueHint("발표 준비 (기한: 다음 주 금요일, 담당: 담당자(부))"))
        assertNull(CalendarDraftRules.dueHint("초안 (기한: 금요일) 작성"))
    }

    @Test fun dueDateAcceptsOnlyExistingIsoOrDottedDates() {
        assertEquals(LocalDate.of(2026, 12, 25), CalendarDraftRules.dueDate("2026-12-25"))
        assertEquals(LocalDate.of(2026, 12, 25), CalendarDraftRules.dueDate("2026.12.25"))
        assertNull(CalendarDraftRules.dueDate("2026-02-30"))
        assertNull(CalendarDraftRules.dueDate("2026.02.30"))
        assertNull(CalendarDraftRules.dueDate("2026-2-5"))
        assertNull(CalendarDraftRules.dueDate("2026-12.25"))
        assertNull(CalendarDraftRules.dueDate("다음 주 금요일"))
        assertNull(CalendarDraftRules.dueDate(null))
    }

    @Test fun allDayRangeIsMidnightInThePhonesZone() {
        val date = LocalDate.of(2026, 12, 25)
        val (start, end) = CalendarDraftRules.allDayRangeMs(date, date, ZoneId.of("Asia/Seoul"))
        assertEquals(Instant.parse("2026-12-24T15:00:00Z").toEpochMilli(), start)
        assertEquals(Instant.parse("2026-12-25T15:00:00Z").toEpochMilli(), end)
        // Three days, the clocks going forward on the second.
        val (from, to) = CalendarDraftRules.allDayRangeMs(LocalDate.of(2027, 3, 13), LocalDate.of(2027, 3, 15), ZoneId.of("America/New_York"))
        assertEquals(Instant.parse("2027-03-13T05:00:00Z").toEpochMilli(), from)
        assertEquals(Instant.parse("2027-03-16T04:00:00Z").toEpochMilli(), to)
    }

    @Test fun timedRangeUsesZoneAndOneHourDefault() {
        val (start, end) = CalendarDraftRules.timedRangeMs(
            LocalDate.of(2026, 12, 25), LocalTime.of(9, 0), ZoneId.of("Asia/Seoul"),
        )
        assertEquals(Instant.parse("2026-12-25T00:00:00Z").toEpochMilli(), start)
        assertEquals(3_600_000L, end - start)
        val custom = CalendarDraftRules.timedRangeMs(
            LocalDate.of(2026, 12, 25), LocalTime.of(9, 30), ZoneId.of("UTC"), durationMin = 90,
        )
        assertEquals(Instant.parse("2026-12-25T09:30:00Z").toEpochMilli(), custom.first)
        assertEquals(90 * 60_000L, custom.second - custom.first)
    }
}
