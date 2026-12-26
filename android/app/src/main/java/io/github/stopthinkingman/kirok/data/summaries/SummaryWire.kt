package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.MindNode
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A stored summary in the bridge's own field names. The bridge refuses the app's storage format. */
object SummaryWire {
    /**
     * Template name for a re-delivery. The PC names its file after the template that was asked for, but an `auto` row is
     * renamed to its result's type. [asked]: what the recording's own summary asks for; `auto` finds the first file again.
     */
    fun template(row: SummaryEntity, type: RecordingType, asked: String): String =
        if (row.isPrimary && asked == RecordingType.AUTO.wire && type in AUTO_TYPES) asked else type.wire

    /** The bridge knows no result of type `auto`: one that never got a type of its own is a memo, as it is stored. [events]: the bridge knows them. */
    fun result(r: SummaryResult, events: Boolean = false): JsonObject = buildJsonObject {
        val type = if (r.type == RecordingType.AUTO) RecordingType.MEMO.wire else r.type.wire
        put("title", r.title); put("type", type); put("summary", r.summary); strings("keywords", r.keywords)
        putJsonObject("${type}_details") {
            when (r.type) {
                RecordingType.CALL -> r.call.let {
                    put("counterparty", it?.counterpart.orEmpty()); put("purpose", it?.purpose.orEmpty())
                    strings("commitments", it?.promises); strings("my_todos", it?.myTodos); strings("their_todos", it?.theirTodos)
                }
                RecordingType.MEETING -> r.meeting.let {
                    strings("agenda_items", it?.agenda); strings("decisions", it?.decisions)
                    strings("action_items", it?.actionItems); strings("open_issues", it?.openIssues)
                }
                RecordingType.LECTURE -> r.lecture.let {
                    strings("outline", it?.outline); strings("key_concepts", it?.keyConcepts)
                    strings("examples", it?.examples); strings("review_questions", it?.reviewQuestions)
                }
                RecordingType.MEMO, RecordingType.AUTO -> r.memo.let {
                    put("cleaned_body", it?.body.orEmpty()); strings("ideas", it?.ideas); strings("next_actions", it?.nextActions)
                }
                RecordingType.INTERVIEW -> r.interview.let {
                    put("interviewee", it?.interviewee.orEmpty())
                    putJsonArray("qa") { it?.qa.orEmpty().forEach { q -> addJsonObject { put("question", q.question); put("answer", q.answer) } } }
                    strings("key_quotes", it?.keyQuotes); strings("insights", it?.insights); strings("follow_ups", it?.followUps)
                }
                RecordingType.BRIEF -> r.brief.let {
                    put("one_liner", it?.oneLiner.orEmpty()); strings("key_points", it?.keyPoints); strings("action_items", it?.actionItems)
                }
                RecordingType.CUSTOM -> r.custom.let {
                    putJsonArray("sections") { it?.sections.orEmpty().forEach { s -> addJsonObject { put("heading", s.heading); strings("items", s.items) } } }
                    strings("action_items", it?.actionItems)
                }
            }
        }
        r.mindmap?.let { put("mindmap", node(it)) }
        if (events && r.events.isNotEmpty()) putJsonArray("events") { r.events.forEach { add(it.toJson()) } }
    }

    private val AUTO_TYPES = setOf(RecordingType.CALL, RecordingType.MEETING, RecordingType.LECTURE, RecordingType.MEMO, RecordingType.INTERVIEW)

    private fun node(n: MindNode): JsonObject = buildJsonObject {
        put("label", n.label); put("t", n.t.orEmpty()); putJsonArray("children") { n.children.forEach { add(node(it)) } }
    }

    private fun JsonObjectBuilder.strings(key: String, items: List<String>?) = putJsonArray(key) { items.orEmpty().forEach { add(it) } }
}
