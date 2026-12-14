package io.github.stopthinkingman.kirok.data.model

/**
 * Local mind map from an existing [SummaryResult] (always available, no bridge needed, works for recordings
 * summarized before v2). Root = title, level 1 = section names, level 2 = items.
 */
object MindmapBuilder {
    const val MAX_SUMMARY_POINTS = 5
    const val MAX_LABEL = 60

    /** The AI mind map when present, otherwise the local one. */
    fun forSummary(s: SummaryResult): MindNode = s.mindmap?.takeIf { it.label.isNotBlank() } ?: fromSummary(s)

    fun fromSummary(s: SummaryResult): MindNode {
        val branches = buildList {
            val points = summaryPoints(s.summary)
            if (points.isNotEmpty()) add(MindNode("핵심 요약", points.map { MindNode(clip(it)) }))
            s.brief?.oneLiner?.let { add(MindNode("한 줄 결론", listOf(MindNode(clip(it))))) }
            s.call?.let { c ->
                val info = listOfNotNull(c.counterpart?.let { "상대: $it" }, c.purpose?.let { "용건: $it" })
                if (info.isNotEmpty()) add(MindNode("통화", info.map { MindNode(clip(it)) }))
            }
            s.interview?.interviewee?.let { add(MindNode("인터뷰 대상", listOf(MindNode(clip(it))))) }
            s.memo?.body?.let { b ->
                val pts = summaryPoints(b)
                if (pts.isNotEmpty()) add(MindNode("본문", pts.map { MindNode(clip(it)) }))
            }
            s.sections().forEach { sec -> add(MindNode(sec.title, sec.items.map { MindNode(clip(it)) })) }
            if (s.keywords.isNotEmpty()) add(MindNode("키워드", s.keywords.map { MindNode("#${clip(it)}") }))
        }
        return MindNode(clip(s.title.ifBlank { "제목 없음" }), branches)
    }

    /** Splits prose into at most [MAX_SUMMARY_POINTS] sentence-like points. */
    fun summaryPoints(text: String): List<String> {
        val lines = text.lines().map { it.trim().removePrefix("-").removePrefix("•").trim() }.filter { it.isNotEmpty() }
        val parts = if (lines.size > 1) lines
        else text.split(Regex("(?<=[.!?。])\\s+|(?<=다\\.)\\s*")).map { it.trim() }.filter { it.isNotEmpty() }
        return parts.take(MAX_SUMMARY_POINTS)
    }

    private fun clip(s: String): String {
        val t = s.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= MAX_LABEL) t else t.take(MAX_LABEL - 1) + "…"
    }

    /** Indented Markdown outline (`- root` / `  - child`), pastes as an outline into Obsidian/Notion. */
    fun toMarkdown(root: MindNode): String = buildString {
        fun walk(n: MindNode, depth: Int) {
            append("  ".repeat(depth)).append("- ").append(n.label)
            n.t?.let { append(" [").append(it).append("]") }
            append('\n')
            n.children.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
    }.trimEnd()
}
