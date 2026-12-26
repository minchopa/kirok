package io.github.stopthinkingman.kirok

import android.provider.CalendarContract
import io.github.stopthinkingman.kirok.data.calendar.CalendarDraft
import io.github.stopthinkingman.kirok.data.calendar.CalendarEntry
import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.export.ExportScope
import io.github.stopthinkingman.kirok.data.export.PdfLayout
import io.github.stopthinkingman.kirok.data.model.MeetingSection
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryEvent
import io.github.stopthinkingman.kirok.data.model.SummaryParser
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.data.summaries.SummaryWire
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import io.github.stopthinkingman.kirok.worker.withEvents
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/** Appointments of a summary (bridge 0.8.0): request, parsing, storage, texts and what the calendar app gets. */
class SummaryEventsTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private val store = Json { ignoreUnknownKeys = true }
    private val wire = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false; encodeDefaults = true } // BridgeClient
    private val full = SummaryEvent("출시 점검 회의", "2027-01-15", "14:00", "15:00", "", "다음 달 15일 오후 2시", "회의실 A, 점검표 지참")
    private val old = SummaryResult("제목", RecordingType.MEETING, "요약", listOf("출시"), meeting = MeetingSection(actionItems = listOf("점검")))

    private fun summary(events: String?) =
        """{"title":"제목","type":"meeting","summary":"요약","keywords":["출시"],"meeting_details":{"action_items":["점검"]}${events?.let { ""","events":$it""" }.orEmpty()}}"""
    private fun events(json: String) = SummaryParser.parse(summary(json)).events
    private fun utc(s: String) = Instant.parse(s).toEpochMilli()

    // ---- request
    private val request = SummaryRequest(
        idempotencyKey = "k", provider = "", fallbackOrder = emptyList(), template = "auto", transcript = "안녕하세요",
        meta = SummaryMeta(titleHint = "t", folderType = "voice", durationSec = 60.0, recordedAt = "2026-12-24T14:30:00Z"),
        includeMindmap = true, recordingId = "sha",
    )

    @Test fun anOlderBridgeGetsTheSameBytesAndKeyAsBefore() {
        val same = request.withEvents(BridgeCapabilities(mindmap = true), utc("2026-12-24T14:30:00Z"), seoul)
        // Written down from v0.12.2, so a new field or another order is noticed.
        assertEquals(
            """{"idempotency_key":"k","provider":"","fallback_order":[],"template":"auto","transcript":"안녕하세요",""" +
                """"meta":{"title_hint":"t","folder_type":"voice","duration_sec":60.0,"recorded_at":"2026-12-24T14:30:00Z","speakers":[]},""" +
                """"include_mindmap":true,"recording_id":"sha","no_sink":false}""",
            wire.encodeToString(SummaryRequest.serializer(), same),
        )
        assertEquals("sha:v3:edf610aab07e8d39", SummaryPlanner.requestKey("sha", same))
    }

    @Test fun aBridgeThatKnowsEventsIsAskedWithTheLocalTime() {
        val caps = BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"events":true}"""))
        assertTrue(caps.events)
        assertFalse(BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"mindmap":true}""")).events)
        val r = request.withEvents(caps, utc("2026-12-24T14:30:00Z"), seoul)
        assertEquals("2026-12-24T23:30:00+09:00", r.meta.recordedAt)
        assertTrue(wire.encodeToString(SummaryRequest.serializer(), r).endsWith(""""include_events":true}"""))
        assertEquals("2026-12-24T14:30:00+00:00", request.withEvents(caps, utc("2026-12-24T14:30:00Z"), ZoneOffset.UTC).meta.recordedAt)
        assertNull(request.withEvents(caps, null, seoul).meta.recordedAt)
    }

    // ---- parsing and storage
    @Test fun parsesEventsAndDropsOnlyWhatIsBroken() {
        assertEquals(listOf(full), events("[${full.toJson()}]"))
        // no date: the time stays, an end day means nothing
        assertEquals(SummaryEvent("통화", start = "09:30", said = "아침에"), events("""[{"title":"통화","date":"","start":"09:30","end":"","end_date":"2027-01-02","when":"아침에","note":""}]""").single())
        // days and times that do not exist
        for (d in listOf("2027-02-30", "2027-1-5", "2027.01.05", "내일", "+2027-01-05"))
            assertEquals(d, "", events("""[{"title":"a","date":"$d","start":"10:00"}]""").single().date)
        for (t in listOf("24:00", "9:00", "10:60", "오후 2시", "10:00:00"))
            assertEquals(t, SummaryEvent("a", "2027-01-05"), events("""[{"title":"a","date":"2027-01-05","start":"$t","end":"11:00"}]""").single())
        assertEquals("", events("""[{"title":"a","date":"2027-01-05","start":"10:00","end":"25:00"}]""").single().end)
        assertEquals("", events("""[{"title":"a","date":"2027-01-05","end_date":"2027-01-04"}]""").single().endDate)
        assertEquals("2028-02-29", events("""[{"title":"a","date":"2028-02-29"}]""").single().date)
        // items
        assertEquals(listOf("b"), events("""["x",null,3,{"title":" "},{"title":5},{"date":"2027-01-05"},{"title":"b","note":{"x":1}}]""").map { it.title })
        assertEquals(SummaryEvent.MAX, events((1..30).joinToString(",", "[", "]") { """{"title":"$it"}""" }).size)
        val long = events("""[{"title":"${"😀".repeat(150)}","when":"${"나".repeat(150)}","note":"${"다".repeat(400)}\n끝"}]""").single()
        assertEquals("😀".repeat(100), long.title); assertEquals(100, long.said.length); assertEquals(300, long.note.length)
    }

    @Test fun missingOrBrokenEventsLeaveTheSummaryAsItWas() {
        for (e in listOf(null, "null", "{}", "\"x\"", "7", "[]", "[[]]")) assertEquals(e, old, SummaryParser.parse(summary(e)))
    }

    @Test fun storedSummariesOfEitherVersionAreRead() {
        // As v0.12.2 stored it; without events the new version writes the same bytes.
        val before = """{"title":"제목","type":"MEETING","summary":"요약","keywords":["출시"],"meeting":{"actionItems":["점검"]}}"""
        assertEquals(old, store.decodeFromString(SummaryResult.serializer(), before))
        assertEquals(before, store.encodeToString(SummaryResult.serializer(), old))
        val new = old.copy(events = listOf(full, SummaryEvent("날짜 없는 일")))
        assertEquals(new, store.decodeFromString(SummaryResult.serializer(), store.encodeToString(SummaryResult.serializer(), new)))
        for (e in listOf("null", "{}", "7", """[{"date":"x"},4]"""))
            assertEquals(e, old, store.decodeFromString(SummaryResult.serializer(), before.dropLast(1) + ""","events":$e}"""))
        // The to-do checks, evidence and mind map hang on the sections: events do not touch them.
        assertEquals(old.sections(), new.sections())
        assertEquals(old.todoCount, new.todoCount)
    }

    @Test fun eventsAreSavedToThePcAgainOnlyForABridgeThatKnowsThem() {
        val r = old.copy(events = listOf(full))
        assertEquals(SummaryWire.result(old).toString(), SummaryWire.result(r).toString())
        assertEquals(SummaryWire.result(old).toString(), SummaryWire.result(old, events = true).toString())
        assertEquals("[${full.toJson()}]", SummaryWire.result(r, events = true)["events"].toString())
        assertEquals("""{"title":"출시 점검 회의","date":"2027-01-15","start":"14:00","end":"15:00","end_date":"","when":"다음 달 15일 오후 2시","note":"회의실 A, 점검표 지참"}""", full.toJson().toString())
    }

    // ---- texts
    @Test fun timeText() {
        assertEquals("2027년 1월 15일 (금) 14:00~15:00", full.timeText)
        assertEquals("2027년 1월 15일 (금)", full.copy(start = "", end = "").timeText)
        assertEquals("2027년 1월 15일 (금) 14:00", full.copy(end = "13:00").timeText) // not taken for the next day
        assertEquals("2027년 1월 15일 (금) ~ 1월 17일 (일)", full.copy(start = "", end = "", endDate = "2027-01-17").timeText)
        assertEquals("2027년 12월 31일 (금) 22:00 ~ 2028년 1월 1일 (토) 02:00", full.copy(date = "2027-12-31", start = "22:00", end = "02:00", endDate = "2028-01-01").timeText)
        assertEquals("다음 주쯤", SummaryEvent("a", start = "09:00", said = "다음 주쯤").timeText)
        assertEquals("", SummaryEvent("a").timeText)
    }

    @Test fun exportsListEventsAndAreUnchangedWithoutThem() {
        fun input(r: SummaryResult) = ExportInput("제목", null, 0, null, r, null)
        val o = ExportOptions(scope = ExportScope.SUMMARY)
        val new = old.copy(events = listOf(full, SummaryEvent("회식", said = "다음 주쯤")))
        val a = "출시 점검 회의 · 2027년 1월 15일 (금) 14:00~15:00 · 회의실 A, 점검표 지참"
        val b = "회식 · 다음 주쯤"
        assertEquals("제목\n\n요약\n\n■ 액션 아이템\n- 점검\n\n#출시", old.toPlainText())
        assertEquals("제목\n\n요약\n\n■ 액션 아이템\n- 점검\n\n■ 일정\n- $a\n- $b\n\n#출시", new.toPlainText())
        assertEquals("# 제목\n\n\n\n## 요약\n\n요약\n\n## 액션 아이템\n\n- [ ] 점검\n\n#출시\n", ExportFormatter.markdown(input(old), o))
        assertEquals("# 제목\n\n\n\n## 요약\n\n요약\n\n## 액션 아이템\n\n- [ ] 점검\n\n## 일정\n\n- $a\n- $b\n\n#출시\n", ExportFormatter.markdown(input(new), o))
        assertEquals("제목\n\n요약\n\n액션 아이템\n• 점검\n", ExportFormatter.clean(input(old), o))
        assertEquals("제목\n\n요약\n\n액션 아이템\n• 점검\n\n일정\n• $a\n• $b\n", ExportFormatter.clean(input(new), o))
        assertTrue(ExportFormatter.plainText(input(new), o).contains("■ 일정\n- $a\n- $b\n"))
        assertEquals(PdfLayout.blocks(input(old), o).map { it.text } + listOf("일정", a, b), PdfLayout.blocks(input(new), o).map { it.text })
    }

    // ---- calendar
    private fun entry(e: SummaryEvent, zone: ZoneId = seoul) = CalendarEntry.of(e, zone)!!
    private fun range(e: SummaryEvent, zone: ZoneId = seoul) = entry(e, zone).let { Triple(it.allDay, Instant.ofEpochMilli(it.beginMs).toString(), Instant.ofEpochMilli(it.endMs).toString()) }

    @Test fun calendarGetsExactlyTitleTimesAndDescription() {
        assertEquals(
            mapOf(
                CalendarContract.Events.TITLE to "출시 점검 회의",
                CalendarContract.EXTRA_EVENT_BEGIN_TIME to utc("2027-01-15T05:00:00Z"),
                CalendarContract.EXTRA_EVENT_END_TIME to utc("2027-01-15T06:00:00Z"),
                CalendarContract.EXTRA_EVENT_ALL_DAY to false,
                CalendarContract.Events.DESCRIPTION to "회의실 A, 점검표 지참\n다음 달 15일 오후 2시",
            ),
            entry(full).extras(),
        )
        assertEquals(utc("2027-01-15T19:00:00Z"), entry(full, ZoneId.of("America/New_York")).beginMs)
        assertFalse(CalendarContract.Events.DESCRIPTION in entry(full.copy(said = "", note = "")).extras())
        assertNull(CalendarEntry.of(full.copy(date = ""), seoul))
    }

    @Test fun calendarRanges() {
        val day = full.copy(start = "", end = "")
        assertEquals(Triple(true, "2027-01-14T15:00:00Z", "2027-01-15T15:00:00Z"), range(day))
        assertEquals(Triple(true, "2027-01-14T15:00:00Z", "2027-01-17T15:00:00Z"), range(day.copy(endDate = "2027-01-17"))) // the last day included
        val hour = Triple(false, "2027-01-15T05:00:00Z", "2027-01-15T06:00:00Z")
        for (end in listOf("", "13:00", "14:00")) assertEquals(end, hour, range(full.copy(end = end)))
        assertEquals(Triple(false, "2027-01-15T14:30:00Z", "2027-01-15T15:30:00Z"), range(full.copy(start = "23:30", end = "01:00")))
        assertEquals(Triple(false, "2027-01-15T05:00:00Z", "2027-01-17T01:00:00Z"), range(full.copy(end = "10:00", endDate = "2027-01-17")))
        assertEquals(Triple(false, "2027-01-15T05:00:00Z", "2027-01-17T06:00:00Z"), range(full.copy(end = "", endDate = "2027-01-17")))
    }

    @Test fun draftOfAnEventKeepsTheKnownTimeAndATodoIsAsBefore() {
        val d = CalendarDraft.ofEvent(full.copy(date = "", end = "15:30"))
        assertEquals(LocalTime.of(14, 0), d.time); assertNull(d.date); assertEquals(90, d.durationMin)
        assertEquals("말한 시간: 다음 달 15일 오후 2시", d.hint); assertEquals(CalendarEntry.description(full), d.description)
        assertEquals(60, CalendarDraft.ofEvent(full.copy(end = "13:00")).durationMin)
        val t = CalendarDraft.ofTodo("견적서 발송 (기한: 2026-12-25)")
        assertEquals("견적서 발송", t.title); assertEquals("기한: 2026-12-25", t.hint); assertEquals("2026-12-25", t.date.toString()); assertNull(t.time)
        assertEquals(4, CalendarEntry.of(t.title, true, t.date!!, null, seoul, t.durationMin, t.description).extras().size)
    }
}
