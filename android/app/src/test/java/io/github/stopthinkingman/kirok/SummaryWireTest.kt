package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.data.summaries.SummaryWire
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the bridge's `summary.Validate` asks of a delivered result; it answered 400 to the app's storage format. */
class SummaryWireTest {
    private val base = SummaryResult("제목", RecordingType.MEMO, "요약", listOf("일정"))
    private val all = listOf(
        base.copy(type = RecordingType.CALL, call = CallSection("상대", "일정", listOf("a"), listOf("b"), listOf("c"))),
        base.copy(type = RecordingType.MEETING, meeting = MeetingSection(listOf("a"), listOf("b"), listOf("c"), listOf("d"))),
        base.copy(type = RecordingType.LECTURE, lecture = LectureSection(listOf("a"), listOf("b"), listOf("c"), listOf("d"))),
        base.copy(type = RecordingType.MEMO, memo = MemoSection("a", listOf("b"), listOf("c"))),
        base.copy(type = RecordingType.INTERVIEW, interview = InterviewSection("a", listOf(QaItem("q", "r")), listOf("b"), listOf("c"), listOf("d"))),
        base.copy(type = RecordingType.BRIEF, brief = BriefSection("a", listOf("b"), listOf("c"))),
        base.copy(type = RecordingType.CUSTOM, custom = CustomSection(listOf(CustomBlock("h", listOf("a", "b"))), listOf("c"))),
    )

    @Test fun everyTypeKeepsItsContentInTheBridgesNames() {
        assertEquals(RecordingType.entries.toSet() - RecordingType.AUTO, all.map { it.type }.toSet())
        for (r in all) {
            val w = SummaryWire.result(r)
            assertEquals(r.type.wire, w["type"]!!.jsonPrimitive.content)
            assertEquals("one details object", listOf(r.type.wire + "_details"), w.keys.filter { it.endsWith("_details") })
            assertEquals(r, SummaryParser.parse(w))
        }
    }

    @Test fun fieldNamesAreTheBridgesSchema() {
        val want = mapOf(
            "call" to "counterparty purpose commitments my_todos their_todos", "meeting" to "agenda_items decisions action_items open_issues",
            "lecture" to "outline key_concepts examples review_questions", "memo" to "cleaned_body ideas next_actions",
            "interview" to "interviewee qa key_quotes insights follow_ups", "brief" to "one_liner key_points action_items",
            "custom" to "sections action_items",
        )
        for (r in all) assertEquals(want[r.type.wire], (SummaryWire.result(r)[r.type.wire + "_details"] as JsonObject).keys.joinToString(" "))
    }

    @Test fun aResultWithoutDetailsStillHasTheObject() {
        assertEquals(0, SummaryWire.result(base)["memo_details"]!!.jsonObject["ideas"]!!.jsonArray.size)
    }

    @Test fun theMindMapStays() {
        val m = MindNode("뿌리", listOf(MindNode("가지", listOf(MindNode("잎", t = "00:10")))))
        assertEquals(m, SummaryParser.parse(SummaryWire.result(all[1].copy(mindmap = m)), durationMs = 60_000).mindmap)
    }

    @Test fun anAutomaticSummaryFindsItsFirstFileAgain() {
        fun row(primary: Boolean) = SummaryEntity(recordingId = 1, templateKey = "builtin:meeting", templateName = "회의", templateHash = "", type = "meeting", state = "DONE", isPrimary = primary)
        assertEquals("auto", SummaryWire.template(row(true), RecordingType.MEETING, "auto"))
        assertEquals("asked for by name", "meeting", SummaryWire.template(row(true), RecordingType.MEETING, "meeting"))
        assertEquals("another summary of the recording", "meeting", SummaryWire.template(row(false), RecordingType.MEETING, "auto"))
        assertEquals("the bridge never picks this one by itself", "brief", SummaryWire.template(row(true), RecordingType.BRIEF, "auto"))
    }

    @Test fun aResultWithoutATypeOfItsOwnGoesAsAMemo() {
        val w = SummaryWire.result(base.copy(type = RecordingType.AUTO))
        assertEquals("memo", w["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("memo_details"), w.keys.filter { it.endsWith("_details") })
    }
}
