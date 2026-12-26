package io.github.stopthinkingman.kirok.data.export

import io.github.stopthinkingman.kirok.data.model.MindNode
import io.github.stopthinkingman.kirok.data.model.MindmapBuilder
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ExportScope(val labelKo: String) { SUMMARY("요약만"), TRANSCRIPT("전사문"), ALL("전체"), MINDMAP("마인드맵") }
enum class ExportFormat(val labelKo: String) { TEXT("텍스트"), MARKDOWN("Markdown"), SRT("SRT 자막"), PDF("PDF"), PNG("PNG") }

data class ExportOptions(
    val scope: ExportScope = ExportScope.ALL,
    val timestamps: Boolean = true,
    val speakerNames: Boolean = true,
    val includeNote: Boolean = false,
    // ---- v3 Phase 2 (§6.10)
    /** 표시·메모 (moments) list; photos as `![](name)` (bundled in a ZIP by the sheet). */
    val includeMoments: Boolean = false,
    /** Transcript from the polished layer where available (read-only view, §6.4). */
    val polished: Boolean = false,
    /** Markdown: "(▶ 03:12)" after summary items that carry evidence. */
    val evidenceTimes: Boolean = true,
)

/** A 표시·메모·사진 entry for export; [photoName] is the file name inside the export bundle. */
data class ExportMoment(val tMs: Long, val text: String?, val photoName: String? = null, val photoText: String? = null)

/** Everything one recording contributes to an export (no Android types, so it is unit-testable). */
data class ExportInput(
    val title: String,
    val recordedAtMs: Long?,
    val durationMs: Long,
    val typeLabel: String?,
    val summary: SummaryResult?,
    val transcript: Transcript?,
    val aliases: Map<String, String> = emptyMap(),
    val userNote: String? = null,
    val tags: List<String> = emptyList(),
    /** Effective utterances (corrections applied): evidence times, polished transcript, SRT. */
    val utterances: List<io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance> = emptyList(),
    /** wordStart → polished text (only lines whose source hash still matches). */
    val polished: Map<Int, String> = emptyMap(),
    val moments: List<ExportMoment> = emptyList(),
    /** "모두": every summary with its chip name; empty = only [summary]. */
    val summaries: List<Pair<String, SummaryResult>> = emptyList(),
) {
    /** The summaries this export prints, each with a heading suffix (null = single summary, plain "요약"). */
    val chosenSummaries: List<Pair<String?, SummaryResult>>
        get() = if (summaries.isNotEmpty()) summaries.map { it.first to it.second } else listOfNotNull(summary?.let { null to it })
}

/** Markdown / plain-text builders for sharing and saving (V2_UX_PLAN §5.3). */
object ExportFormatter {
    private val DATE = DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm")

    fun markdown(i: ExportInput, o: ExportOptions = ExportOptions(), zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        appendLine("# ${i.title}")
        appendLine()
        appendLine(meta(i, zone).joinToString(" · "))
        if (i.tags.isNotEmpty()) appendLine(i.tags.joinToString(" ") { "#$it" })
        val s = i.summary
        if (o.scope == ExportScope.MINDMAP) {
            appendLine()
            appendLine("## 마인드맵")
            appendLine()
            appendLine(MindmapBuilder.toMarkdown(mindmapOf(i) ?: MindNode(i.title)))
        }
        if (o.scope == ExportScope.SUMMARY || o.scope == ExportScope.ALL) i.chosenSummaries.forEach { (name, s) ->
            appendLine()
            appendLine(if (name == null) "## 요약" else "## 요약 · $name")
            appendLine()
            appendLine(s.summary + evidence(i, o, s.evidenceFor("summary")))
            s.brief?.oneLiner?.let { appendLine(); appendLine("**한 줄 결론:** $it") }
            s.call?.let { c ->
                val info = listOfNotNull(c.counterpart?.let { "- 상대: $it" }, c.purpose?.let { "- 용건: $it" })
                if (info.isNotEmpty()) { appendLine(); appendLine("## 통화"); appendLine(); info.forEach(::appendLine) }
            }
            s.interview?.interviewee?.let { appendLine(); appendLine("**인터뷰 대상:** $it") }
            s.memo?.body?.let { appendLine(); appendLine("## 본문"); appendLine(); appendLine(it) }
            s.sections().forEach { sec ->
                appendLine()
                appendLine("## ${sec.title}")
                appendLine()
                sec.items.forEachIndexed { idx, it -> appendLine((if (sec.isTodo) "- [ ] $it" else "- $it") + evidence(i, o, s.evidenceFor(sec, idx))) }
            }
            if (s.events.isNotEmpty()) {
                appendLine()
                appendLine("## ${SummaryResult.EVENTS_TITLE}")
                appendLine()
                s.events.forEach { appendLine("- ${it.line}") }
            }
            if (s.keywords.isNotEmpty()) { appendLine(); appendLine(s.keywords.joinToString(" ") { "#$it" }) }
        }
        if (o.includeNote && !i.userNote.isNullOrBlank()) {
            appendLine()
            appendLine("## 내 메모")
            appendLine()
            appendLine(i.userNote.trim())
        }
        if (o.includeMoments && i.moments.isNotEmpty()) {
            appendLine()
            appendLine("## 표시·메모")
            appendLine()
            i.moments.sortedBy { it.tMs }.forEach { m ->
                appendLine("- [${TranscriptFormatter.timestamp(m.tMs)}] " + (m.text?.trim()?.takeIf { it.isNotEmpty() } ?: if (m.photoName != null) "사진" else "표시"))
                m.photoName?.let { appendLine("  ![]($it)") }
            }
        }
        if ((o.scope == ExportScope.TRANSCRIPT || o.scope == ExportScope.ALL) && i.transcript != null) {
            appendLine()
            appendLine(if (o.polished && i.polished.isNotEmpty()) "## 전사문 (정리본)" else "## 전사문")
            appendLine()
            transcriptLines(i, o, markdown = true).forEach { appendLine(it); appendLine() }
        }
    }.trimEnd() + "\n"

    fun plainText(i: ExportInput, o: ExportOptions = ExportOptions(), zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        appendLine(i.title)
        appendLine(meta(i, zone).joinToString(" · "))
        val s = i.summary
        if (o.scope == ExportScope.MINDMAP) {
            appendLine()
            appendLine(MindmapBuilder.toMarkdown(mindmapOf(i) ?: MindNode(i.title)).replace("- ", "• "))
        }
        if (o.scope == ExportScope.SUMMARY || o.scope == ExportScope.ALL) i.chosenSummaries.forEach { (name, sum) ->
            appendLine()
            name?.let { appendLine("■ 요약 · $it") }
            // toPlainText starts with the title, already printed above.
            appendLine(sum.toPlainText().lines().drop(1).joinToString("\n").trim())
        }
        if (o.includeNote && !i.userNote.isNullOrBlank()) {
            appendLine()
            appendLine("■ 내 메모")
            appendLine(i.userNote.trim())
        }
        if (o.includeMoments && i.moments.isNotEmpty()) {
            appendLine()
            appendLine("■ 표시·메모")
            i.moments.sortedBy { it.tMs }.forEach { m ->
                appendLine("[${TranscriptFormatter.timestamp(m.tMs)}] " + (m.text?.trim()?.takeIf { it.isNotEmpty() } ?: if (m.photoName != null) "사진" else "표시"))
            }
        }
        if ((o.scope == ExportScope.TRANSCRIPT || o.scope == ExportScope.ALL) && i.transcript != null) {
            appendLine()
            appendLine("■ 전사문")
            transcriptLines(i, o, markdown = false).forEach(::appendLine)
        }
    }.trimEnd() + "\n"

    /** Several recordings (multi-select share): one document per recording, separated by rules. */
    fun markdownMany(items: List<ExportInput>, o: ExportOptions = ExportOptions(), zone: ZoneId = ZoneId.systemDefault()): String =
        items.joinToString("\n---\n\n") { markdown(it, o, zone) }

    fun mindmapOf(i: ExportInput): MindNode? = i.summary?.let(MindmapBuilder::forSummary)

    private fun meta(i: ExportInput, zone: ZoneId): List<String> = listOfNotNull(
        i.recordedAtMs?.let { DATE.format(Instant.ofEpochMilli(it).atZone(zone)) },
        i.durationMs.takeIf { it > 0 }?.let { TranscriptFormatter.timestamp(it) },
        i.typeLabel,
    )

    /** " (▶ 03:12)" for the first evidence utterance (Markdown only, when times are on). */
    private fun evidence(i: ExportInput, o: ExportOptions, us: List<Int>): String {
        if (!o.evidenceTimes || us.isEmpty()) return ""
        val u = i.utterances.firstOrNull { it.n == us.first() } ?: return ""
        return " (▶ ${TranscriptFormatter.timestamp(u.startMs)})"
    }

    private fun transcriptLines(i: ExportInput, o: ExportOptions, markdown: Boolean): List<String> {
        val t = i.transcript ?: return emptyList()
        val aliases = i.aliases
        if (o.polished && i.utterances.isNotEmpty() && t.words.isNotEmpty()) {
            return i.utterances.map { u ->
                val who = if (o.speakerNames && u.speaker != null) SpeakerLabels.display(u.speaker, aliases) else null
                val ts = if (o.timestamps) "[${TranscriptFormatter.timestamp(u.startMs)}]" else null
                val text = i.polished[u.wordStart] ?: u.text
                if (markdown) listOfNotNull(who?.let { "**$it**" }, ts, text).joinToString(" ")
                else listOfNotNull(ts, who?.let { "$it:" }, text).joinToString(" ")
            }
        }
        if (t.words.isEmpty()) return listOf(t.text)
        return t.utterances().map { u ->
            val who = if (o.speakerNames && u.speaker != null) SpeakerLabels.display(u.speaker, aliases) else null
            val ts = if (o.timestamps) "[${TranscriptFormatter.timestamp(u.startMs)}]" else null
            if (markdown) listOfNotNull(who?.let { "**$it**" }, ts, u.text).joinToString(" ")
            else listOfNotNull(ts, who?.let { "$it:" }, u.text).joinToString(" ")
        }
    }

    /**
     * 클린 복사 (§6.10): no symbols, timestamps or speaker labels — paragraphs ready for a messenger or mail.
     * Summary: title + body + "• item" lines; transcript: one paragraph per utterance (polished if chosen).
     */
    fun clean(i: ExportInput, o: ExportOptions = ExportOptions()): String = buildString {
        appendLine(i.title)
        if (o.scope == ExportScope.SUMMARY || o.scope == ExportScope.ALL || o.scope == ExportScope.MINDMAP) i.chosenSummaries.forEach { (name, s) ->
            appendLine()
            name?.let { appendLine(it) }
            appendLine(s.summary.trim())
            s.brief?.oneLiner?.let { appendLine(it) }
            s.memo?.body?.let { appendLine(); appendLine(it.trim()) }
            s.sections().forEach { sec ->
                appendLine()
                appendLine(sec.title)
                sec.items.forEach { appendLine("• $it") }
            }
            if (s.events.isNotEmpty()) {
                appendLine()
                appendLine(SummaryResult.EVENTS_TITLE)
                s.events.forEach { appendLine("• ${it.line}") }
            }
        }
        if (o.includeNote && !i.userNote.isNullOrBlank()) { appendLine(); appendLine(i.userNote.trim()) }
        if ((o.scope == ExportScope.TRANSCRIPT || o.scope == ExportScope.ALL) && i.transcript != null) {
            val paras = if (i.utterances.isNotEmpty() && i.transcript.words.isNotEmpty()) i.utterances.map { u -> if (o.polished) i.polished[u.wordStart] ?: u.text else u.text }
            else if (i.transcript.words.isNotEmpty()) i.transcript.utterances().map { it.text } else listOf(i.transcript.text)
            paras.map { it.trim() }.filter { it.isNotEmpty() }.forEach { appendLine(); appendLine(it) }
        }
    }.trimEnd() + "\n"

    /** File name without characters that providers reject. */
    fun fileName(title: String, ext: String): String {
        val base = title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ").replace(Regex("\\s+"), " ").trim().take(60)
        return (base.ifEmpty { "녹음" }) + "." + ext
    }
}
