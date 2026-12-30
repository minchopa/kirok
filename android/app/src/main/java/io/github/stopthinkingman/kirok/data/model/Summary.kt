package io.github.stopthinkingman.kirok.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
data class CallSection(
    val counterpart: String? = null,
    val purpose: String? = null,
    val promises: List<String> = emptyList(),
    val myTodos: List<String> = emptyList(),
    val theirTodos: List<String> = emptyList(),
)

@Serializable
data class MeetingSection(
    val agenda: List<String> = emptyList(),
    val decisions: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val openIssues: List<String> = emptyList(),
)

@Serializable
data class LectureSection(
    val outline: List<String> = emptyList(),
    val keyConcepts: List<String> = emptyList(),
    val examples: List<String> = emptyList(),
    val reviewQuestions: List<String> = emptyList(),
)

@Serializable
data class MemoSection(
    val body: String? = null,
    val ideas: List<String> = emptyList(),
    val nextActions: List<String> = emptyList(),
)

@Serializable
data class QaItem(val question: String, val answer: String = "")

@Serializable
data class InterviewSection(
    val interviewee: String? = null,
    val qa: List<QaItem> = emptyList(),
    val keyQuotes: List<String> = emptyList(),
    val insights: List<String> = emptyList(),
    val followUps: List<String> = emptyList(),
)

@Serializable
data class BriefSection(
    val oneLiner: String? = null,
    val keyPoints: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
)

/** User template result (`custom_details`, §8.2): headings chosen by the template, items as plain strings. */
@Serializable
data class CustomBlock(val heading: String, val items: List<String> = emptyList())

@Serializable
data class CustomSection(val sections: List<CustomBlock> = emptyList(), val actionItems: List<String> = emptyList())

/**
 * "This item is based on utterances [u]" (§6.5). [section] is the bridge field name, [index] the position in that
 * array (0 for single-string fields), [sub] the nested position (custom `sections[i].items[j]`) or -1.
 * Utterance numbers index `Transcript.utterances()` and stay stable (the original words never change).
 */
@Serializable
data class EvidenceRef(val section: String, val index: Int, val sub: Int = -1, val u: List<Int>)

/**
 * A titled list section, in display order (shared by the summary tab, mind map and export).
 * [key] is the bridge field name (evidence lookup), [group] the custom block index (else -1).
 */
data class SummarySection(val title: String, val items: List<String>, val isTodo: Boolean = false, val key: String = "", val group: Int = -1)

@Serializable
data class SpeakerLabel(val id: String, val name: String, val confidence: String)

@Serializable
data class SummaryResult(
    val title: String,
    val type: RecordingType,
    val summary: String,
    val keywords: List<String> = emptyList(),
    val call: CallSection? = null,
    val meeting: MeetingSection? = null,
    val lecture: LectureSection? = null,
    val memo: MemoSection? = null,
    val interview: InterviewSection? = null,
    val brief: BriefSection? = null,
    /** AI-generated mind map (new bridges with `include_mindmap`); null → built locally. */
    val mindmap: MindNode? = null,
    val speakerLabels: List<SpeakerLabel> = emptyList(),
    // ---- v3
    val custom: CustomSection? = null,
    /** Validated evidence (empty for old results / old bridges → no chips). */
    val evidence: List<EvidenceRef> = emptyList(),
    /** Appointments (bridge 0.8.0). Not part of [sections]: those carry the to-do checks, evidence and the mind map. */
    @Serializable(with = StoredEvents::class) val events: List<SummaryEvent> = emptyList(),
) {
    /** Utterance numbers backing an item of a section (first one is shown on the chip). */
    fun evidenceFor(section: SummarySection, itemIndex: Int): List<Int> =
        if (section.group >= 0) evidence.firstOrNull { it.section == section.key && it.index == section.group && it.sub == itemIndex }?.u.orEmpty()
        else evidence.firstOrNull { it.section == section.key && it.index == itemIndex }?.u.orEmpty()

    fun evidenceFor(field: String): List<Int> = evidence.firstOrNull { it.section == field && it.index == 0 }?.u.orEmpty()

    val firstLine: String get() = summary.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

    val todoCount: Int
        get() = (call?.myTodos?.size ?: 0) + (call?.theirTodos?.size ?: 0) +
            (meeting?.actionItems?.size ?: 0) + (memo?.nextActions?.size ?: 0) +
            (brief?.actionItems?.size ?: 0) + (interview?.followUps?.size ?: 0) + (custom?.actionItems?.size ?: 0)

    /** Typed sections as titled lists (empty ones dropped). Free-text fields are separate. */
    fun sections(): List<SummarySection> = buildList {
        fun add(title: String, items: List<String>, todo: Boolean = false, key: String = "", group: Int = -1) {
            if (items.isNotEmpty()) add(SummarySection(title, items, todo, key, group))
        }
        call?.let {
            add("약속한 것", it.promises, key = "commitments"); add("내 할 일", it.myTodos, true, "my_todos")
            add("상대 할 일", it.theirTodos, true, "their_todos")
        }
        meeting?.let {
            add("안건", it.agenda, key = "agenda_items"); add("결정 사항", it.decisions, key = "decisions")
            add("액션 아이템", it.actionItems, true, "action_items"); add("미결 사항", it.openIssues, key = "open_issues")
        }
        lecture?.let {
            add("목차", it.outline, key = "outline"); add("핵심 개념", it.keyConcepts, key = "key_concepts")
            add("예시", it.examples, key = "examples"); add("복습 질문", it.reviewQuestions, key = "review_questions")
        }
        memo?.let { add("아이디어", it.ideas, key = "ideas"); add("다음 행동", it.nextActions, true, "next_actions") }
        interview?.let {
            add("질문별 답변", it.qa.map { q -> if (q.answer.isBlank()) q.question else "${q.question} — ${q.answer}" }, key = "qa")
            add("인상적인 발언", it.keyQuotes, key = "key_quotes"); add("인사이트", it.insights, key = "insights")
            add("후속 질문", it.followUps, true, "follow_ups")
        }
        brief?.let { add("핵심", it.keyPoints, key = "key_points"); add("할 일", it.actionItems, true, "action_items") }
        custom?.let { c ->
            c.sections.forEachIndexed { i, b -> add(b.heading, b.items, key = "sections", group = i) }
            add("할 일", c.actionItems, true, "action_items")
        }
    }

    /** Flat text used for full-text search and sharing. */
    fun toPlainText(): String = buildString {
        appendLine(title)
        appendLine()
        appendLine(summary)
        fun section(name: String, items: List<String>) {
            if (items.isEmpty()) return
            appendLine()
            appendLine("■ $name")
            items.forEach { appendLine("- $it") }
        }
        call?.let {
            it.counterpart?.let { c -> appendLine(); appendLine("상대: $c") }
            it.purpose?.let { p -> appendLine("용건: $p") }
            section("약속", it.promises); section("내 할 일", it.myTodos); section("상대 할 일", it.theirTodos)
        }
        meeting?.let {
            section("안건", it.agenda); section("결정 사항", it.decisions)
            section("액션 아이템", it.actionItems); section("미결 사항", it.openIssues)
        }
        lecture?.let {
            section("목차", it.outline); section("핵심 개념", it.keyConcepts)
            section("예시", it.examples); section("복습 질문", it.reviewQuestions)
        }
        memo?.let {
            it.body?.let { b -> appendLine(); appendLine(b) }
            section("아이디어", it.ideas); section("다음 행동", it.nextActions)
        }
        interview?.let {
            it.interviewee?.let { who -> appendLine(); appendLine("인터뷰 대상: $who") }
            section("질문별 답변", it.qa.map { q -> if (q.answer.isBlank()) q.question else "${q.question} — ${q.answer}" })
            section("인상적인 발언", it.keyQuotes); section("인사이트", it.insights); section("후속 질문", it.followUps)
        }
        brief?.let {
            it.oneLiner?.let { o -> appendLine(); appendLine("한 줄 결론: $o") }
            section("핵심", it.keyPoints); section("할 일", it.actionItems)
        }
        custom?.let {
            it.sections.forEach { b -> section(b.heading, b.items) }
            section("할 일", it.actionItems)
        }
        section(EVENTS_TITLE, events.map { it.line })
        if (keywords.isNotEmpty()) { appendLine(); appendLine(keywords.joinToString(" ") { "#$it" }) }
    }.trim()

    companion object {
        const val EVENTS_TITLE = "일정"
    }
}

class SummaryParseException(message: String) : Exception(message)

/**
 * Lenient parser for the typed summary JSON returned by the PC bridge.
 * Accepts sections nested under their type key (`"call": {...}`), under `"sections"`,
 * or flattened at the top level; list items may be strings or objects.
 */
object SummaryParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    const val MINDMAP_MAX_DEPTH = 5
    const val MINDMAP_MAX_NODES = 200
    const val MINDMAP_MAX_LABEL = 80

    const val MAX_EVIDENCE = 120
    const val MAX_EVIDENCE_U = 3

    fun parse(raw: String, fallbackType: RecordingType = RecordingType.MEMO, durationMs: Long? = null, maxU: Int? = null): SummaryResult {
        val trimmed = stripFences(raw)
        val element = try {
            json.parseToJsonElement(trimmed)
        } catch (e: Exception) {
            throw SummaryParseException("요약 JSON을 해석할 수 없습니다: ${e.message}")
        }
        return parse(element, fallbackType, durationMs, maxU)
    }

    /** [maxU]: highest utterance number sent with `include_evidence`; null → evidence is dropped. */
    fun parse(
        element: JsonElement, fallbackType: RecordingType = RecordingType.MEMO, durationMs: Long? = null, maxU: Int? = null,
    ): SummaryResult {
        var obj = element as? JsonObject ?: throw SummaryParseException("요약 결과가 JSON 객체가 아닙니다")
        // Unwrap {"result": {...}} / {"summary": {...object...}} envelopes.
        for (key in listOf("result", "data")) {
            (obj[key] as? JsonObject)?.let { obj = it }
        }
        (obj["summary"] as? JsonObject)?.let { inner -> if (inner.containsKey("title") || inner.containsKey("summary")) obj = inner }

        val type = RecordingType.fromWire(str(obj["type"]))?.takeIf { it != RecordingType.AUTO } ?: fallbackType
        val summary = str(obj["summary"]) ?: str(obj["overview"]) ?: ""
        val title = str(obj["title"])?.takeIf { it.isNotBlank() }
            ?: summary.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(40)
            ?: "제목 없음"
        if (summary.isBlank() && obj.keys.none { k -> RecordingType.entries.any { k == it.wire || k == "${it.wire}_details" } || k == "sections" || k == "custom_details" }) {
            throw SummaryParseException("요약 본문(summary)이 비어 있습니다")
        }
        val keywords = list(obj["keywords"] ?: obj["tags"])
        val sections = obj["sections"] as? JsonObject
        fun explicit(key: String): JsonObject? =
            (obj["${key}_details"] as? JsonObject) ?: (obj[key] as? JsonObject) ?: (sections?.get(key) as? JsonObject)
        fun sectionFor(key: String): JsonObject? =
            explicit(key) ?: if (type.wire == key) (sections ?: obj) else null

        val call = sectionFor("call")?.let { s ->
            CallSection(
                counterpart = str(s["counterparty"] ?: s["counterpart"] ?: s["other_party"] ?: s["contact"])?.takeIf { it.isNotBlank() },
                purpose = str(s["purpose"] ?: s["topic"])?.takeIf { it.isNotBlank() },
                promises = list(s["commitments"] ?: s["promises"] ?: s["appointments"]),
                myTodos = list(s["my_todos"] ?: s["myTodos"] ?: s["my_tasks"]),
                theirTodos = list(s["their_todos"] ?: s["theirTodos"] ?: s["their_tasks"]),
            )
        }
        val meeting = sectionFor("meeting")?.let { s ->
            MeetingSection(
                agenda = list(s["agenda_items"] ?: s["agenda"] ?: s["topics"]),
                decisions = list(s["decisions"]),
                actionItems = list(s["action_items"] ?: s["actionItems"] ?: s["todos"]),
                openIssues = list(s["open_issues"] ?: s["openIssues"] ?: s["unresolved"]),
            )
        }
        val lecture = sectionFor("lecture")?.let { s ->
            LectureSection(
                outline = list(s["outline"] ?: s["toc"]),
                keyConcepts = list(s["key_concepts"] ?: s["keyConcepts"] ?: s["concepts"]),
                examples = list(s["examples"]),
                reviewQuestions = list(s["review_questions"] ?: s["reviewQuestions"] ?: s["questions"]),
            )
        }
        val memo = sectionFor("memo")?.let { s ->
            MemoSection(
                body = str(s["cleaned_body"] ?: s["body"] ?: s["content"])?.takeIf { it.isNotBlank() },
                ideas = list(s["ideas"]),
                nextActions = list(s["next_actions"] ?: s["nextActions"] ?: s["todos"]),
            )
        }
        val interview = sectionFor("interview")?.let { s ->
            InterviewSection(
                interviewee = str(s["interviewee"] ?: s["guest"])?.takeIf { it.isNotBlank() },
                qa = qaList(s["qa"] ?: s["questions_answers"]),
                keyQuotes = list(s["key_quotes"] ?: s["keyQuotes"] ?: s["quotes"]),
                insights = list(s["insights"]),
                followUps = list(s["follow_ups"] ?: s["followUps"]),
            )
        }
        val brief = sectionFor("brief")?.let { s ->
            BriefSection(
                oneLiner = str(s["one_liner"] ?: s["oneLiner"] ?: s["conclusion"])?.takeIf { it.isNotBlank() },
                keyPoints = list(s["key_points"] ?: s["keyPoints"] ?: s["points"]),
                actionItems = list(s["action_items"] ?: s["actionItems"] ?: s["todos"]),
            )
        }
        val custom = (obj["custom_details"] as? JsonObject)?.let { c ->
            CustomSection(
                sections = (c["sections"] as? JsonArray).orEmpty().mapNotNull { b ->
                    val o = b as? JsonObject ?: return@mapNotNull null
                    val heading = str(o["heading"] ?: o["title"])?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    CustomBlock(heading.take(60), list(o["items"]).take(20))
                }.take(12),
                actionItems = list(c["action_items"]),
            )
        }?.takeIf { type == RecordingType.CUSTOM || it.sections.isNotEmpty() }
        val base = SummaryResult(
            speakerLabels = (obj["speaker_labels"] as? JsonArray).orEmpty().mapNotNull { element ->
                val o = element as? JsonObject ?: return@mapNotNull null
                fun field(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                SpeakerLabel(field("id") ?: return@mapNotNull null, field("name") ?: return@mapNotNull null,
                    field("confidence") ?: return@mapNotNull null)
            },
            title = title.trim(),
            type = type,
            summary = summary.trim(),
            keywords = keywords,
            call = call?.takeIf { type == RecordingType.CALL || explicit("call") != null },
            meeting = meeting?.takeIf { type == RecordingType.MEETING || explicit("meeting") != null },
            lecture = lecture?.takeIf { type == RecordingType.LECTURE || explicit("lecture") != null },
            memo = memo?.takeIf { type == RecordingType.MEMO || explicit("memo") != null },
            interview = interview?.takeIf { type == RecordingType.INTERVIEW || explicit("interview") != null },
            brief = brief?.takeIf { type == RecordingType.BRIEF || explicit("brief") != null },
            mindmap = parseMindmap(obj["mindmap"], durationMs),
            custom = custom,
            events = SummaryEvent.parse(obj["events"]),
        )
        return if (maxU == null) base else base.copy(evidence = parseEvidence(obj["evidence"], base, maxU))
    }

    /**
     * Keeps only evidence that points at an existing item (section key of this result, index/sub in range) and at
     * utterances that were actually sent (0..[maxU]); at most [MAX_EVIDENCE_U] per item. Anything broken → dropped.
     */
    fun parseEvidence(e: JsonElement?, r: SummaryResult, maxU: Int): List<EvidenceRef> {
        val arr = e as? JsonArray ?: return emptyList()
        val sizes = mutableMapOf<String, Int>()
        r.sections().filter { it.group < 0 }.forEach { sizes[it.key] = it.items.size }
        if (r.summary.isNotBlank()) sizes["summary"] = 1
        r.memo?.body?.let { sizes["cleaned_body"] = 1 }
        r.brief?.oneLiner?.let { sizes["one_liner"] = 1 }
        r.call?.purpose?.let { sizes["purpose"] = 1 }
        val custom = r.custom?.sections.orEmpty()
        val out = mutableListOf<EvidenceRef>()
        val seen = mutableSetOf<Triple<String, Int, Int>>()
        for (item in arr) {
            if (out.size >= MAX_EVIDENCE) break
            val o = item as? JsonObject ?: continue
            val section = str(o["section"])?.trim() ?: continue
            val index = (o["index"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: continue
            val sub = (o["sub"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1
            val ok = if (section == "sections") index in custom.indices && sub in custom[index].items.indices
            else index in 0 until (sizes[section] ?: 0)
            if (!ok) continue
            val u = (o["u"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }
                .filter { it in 0..maxU }.distinct().sorted().take(MAX_EVIDENCE_U)
            if (u.isEmpty()) continue
            val subKey = if (section == "sections") sub else -1
            if (!seen.add(Triple(section, index, subKey))) continue
            out += EvidenceRef(section, index, subKey, u)
        }
        return out
    }

    private fun qaList(e: JsonElement?): List<QaItem> = when (e) {
        is JsonArray -> e.mapNotNull { item ->
            when (item) {
                is JsonObject -> {
                    val q = str(item["question"] ?: item["q"])?.trim().orEmpty()
                    val a = str(item["answer"] ?: item["a"])?.trim().orEmpty()
                    if (q.isEmpty() && a.isEmpty()) null else QaItem(q.ifEmpty { a }, if (q.isEmpty()) "" else a)
                }
                else -> str(item)?.trim()?.takeIf { it.isNotEmpty() }?.let { QaItem(it) }
            }
        }
        else -> list(e).map { QaItem(it) }
    }

    /**
     * Lenient mind map parsing: object children recurse, string children become leaves. Depth is capped at
     * [MINDMAP_MAX_DEPTH], total nodes at [MINDMAP_MAX_NODES]; `t` is kept only when it is a valid `mm:ss` /
     * `h:mm:ss` within the recording. Anything broken yields null (the summary itself still succeeds).
     */
    fun parseMindmap(e: JsonElement?, durationMs: Long? = null): MindNode? {
        val budget = intArrayOf(MINDMAP_MAX_NODES)
        fun node(el: JsonElement, depth: Int): MindNode? {
            if (budget[0] <= 0 || depth > MINDMAP_MAX_DEPTH) return null
            return when (el) {
                is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && el.isString }
                    ?.let { budget[0]--; MindNode(it.take(MINDMAP_MAX_LABEL)) }
                is JsonObject -> {
                    val label = str(el["label"] ?: el["title"] ?: el["name"] ?: el["text"])?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: return null
                    budget[0]--
                    val t = str(el["t"] ?: el["time"])?.trim()?.takeIf { Timestamps.validWithin(it, durationMs) != null }
                    val kids = (el["children"] as? JsonArray).orEmpty().mapNotNull { node(it, depth + 1) }
                    MindNode(label.take(MINDMAP_MAX_LABEL), kids, t)
                }
                else -> null
            }
        }
        return when (e) {
            null, JsonNull -> null
            else -> runCatching { node(e, 1) }.getOrNull()
        }
    }

    private fun stripFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        return t.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    }

    internal fun str(e: JsonElement?): String? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> e.contentOrNull
        is JsonArray -> e.mapNotNull { str(it) }.joinToString("\n").ifBlank { null }
        is JsonObject -> itemText(e)
    }

    internal fun list(e: JsonElement?): List<String> = when (e) {
        null, JsonNull -> emptyList()
        is JsonArray -> e.mapNotNull { item ->
            when (item) {
                is JsonObject -> itemText(item)
                else -> str(item)
            }?.trim()?.takeIf { it.isNotEmpty() }
        }
        is JsonPrimitive -> listOfNotNull(e.contentOrNull?.trim()?.takeIf { it.isNotEmpty() })
        is JsonObject -> listOfNotNull(itemText(e))
    }

    /** Renders an object list item (e.g. {"owner":"김팀장","task":"보고서","due":"금요일"}) as one line. */
    private fun itemText(o: JsonObject): String? {
        val main = listOf("task", "text", "title", "item", "topic", "term", "question", "content", "description", "concept", "name")
            .firstNotNullOfOrNull { str(o[it])?.takeIf { s -> s.isNotBlank() } }
            ?: return o.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(" · ").ifBlank { null }
        val extras = buildList {
            str(o["owner"] ?: o["assignee"] ?: o["who"])?.takeIf { it.isNotBlank() }?.let { add("담당: $it") }
            str(o["due"] ?: o["deadline"] ?: o["when"] ?: o["date"])?.takeIf { it.isNotBlank() }?.let { add("기한: $it") }
            str(o["discussion"] ?: o["detail"] ?: o["answer"] ?: o["definition"] ?: o["explanation"])?.let { add(it) }
            (o["points"] as? JsonArray)?.mapNotNull { str(it) }?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
                ?.let { add(it.joinToString("; ")) }
        }
        return if (extras.isEmpty()) main else "$main (${extras.joinToString(", ")})"
    }
}
