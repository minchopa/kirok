package io.github.stopthinkingman.kirok.data.export

import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One block of the PDF document (rendered with StaticLayout on Android, laid out by [PdfLayout.paginate]). */
data class PdfBlock(val kind: Kind, val text: String = "", val photoPath: String? = null, val checked: Boolean = false) {
    enum class Kind { TITLE, META, HEADING, BODY, BULLET, TODO, SPEAKER, IMAGE }
}

/** A run of lines of one block placed on a page at [y] (points from the top margin). */
data class PdfPlacement(val page: Int, val block: Int, val lineStart: Int, val lineEnd: Int, val y: Float)

data class PdfPages(val placements: List<PdfPlacement>, val pageCount: Int, val truncated: Boolean)

/**
 * Device-independent part of the PDF export (§6.10): which blocks, and how they break across A4 pages. No external
 * library; the Android side measures line heights (system font → Hangul works) and draws.
 */
object PdfLayout {
    const val PAGE_W = 595f // A4 in points
    const val PAGE_H = 842f
    const val MARGIN = 48f
    const val MAX_PAGES = 200
    const val BLOCK_GAP = 6f
    private val DATE = DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm")

    val contentHeight: Float get() = PAGE_H - MARGIN * 2
    val contentWidth: Float get() = PAGE_W - MARGIN * 2

    fun blocks(i: ExportInput, o: ExportOptions, zone: ZoneId = ZoneId.systemDefault()): List<PdfBlock> = buildList {
        add(PdfBlock(PdfBlock.Kind.TITLE, i.title))
        add(PdfBlock(PdfBlock.Kind.META, listOfNotNull(
            i.recordedAtMs?.let { DATE.format(Instant.ofEpochMilli(it).atZone(zone)) },
            i.durationMs.takeIf { it > 0 }?.let { TranscriptFormatter.timestamp(it) },
            i.typeLabel,
        ).joinToString(" · ") + if (i.tags.isNotEmpty()) "   " + i.tags.joinToString(" ") { "#$it" } else ""))
        if (o.scope == ExportScope.SUMMARY || o.scope == ExportScope.ALL || o.scope == ExportScope.MINDMAP) i.chosenSummaries.forEach { (name, s) ->
            add(PdfBlock(PdfBlock.Kind.HEADING, if (name == null) "요약" else "요약 · $name"))
            add(PdfBlock(PdfBlock.Kind.BODY, s.summary))
            s.brief?.oneLiner?.let { add(PdfBlock(PdfBlock.Kind.BODY, "한 줄 결론: $it")) }
            s.memo?.body?.let { add(PdfBlock(PdfBlock.Kind.BODY, it)) }
            s.sections().forEach { sec ->
                add(PdfBlock(PdfBlock.Kind.HEADING, sec.title))
                sec.items.forEach { add(PdfBlock(if (sec.isTodo) PdfBlock.Kind.TODO else PdfBlock.Kind.BULLET, it)) }
            }
            if (s.events.isNotEmpty()) {
                add(PdfBlock(PdfBlock.Kind.HEADING, SummaryResult.EVENTS_TITLE))
                s.events.forEach { add(PdfBlock(PdfBlock.Kind.BULLET, it.line)) }
            }
        }
        if (o.includeNote && !i.userNote.isNullOrBlank()) {
            add(PdfBlock(PdfBlock.Kind.HEADING, "내 메모"))
            add(PdfBlock(PdfBlock.Kind.BODY, i.userNote.trim()))
        }
        if (o.includeMoments && i.moments.isNotEmpty()) {
            add(PdfBlock(PdfBlock.Kind.HEADING, "표시·메모"))
            i.moments.sortedBy { it.tMs }.forEach { m ->
                add(PdfBlock(PdfBlock.Kind.BULLET, "[${TranscriptFormatter.timestamp(m.tMs)}] " + (m.text?.trim()?.takeIf { it.isNotEmpty() } ?: if (m.photoName != null) "사진" else "표시")))
                m.photoName?.let { add(PdfBlock(PdfBlock.Kind.IMAGE, photoPath = it)) }
            }
        }
        if ((o.scope == ExportScope.TRANSCRIPT || o.scope == ExportScope.ALL) && i.transcript != null) {
            add(PdfBlock(PdfBlock.Kind.HEADING, if (o.polished && i.polished.isNotEmpty()) "전사문 (정리본)" else "전사문"))
            if (i.utterances.isNotEmpty() && i.transcript.words.isNotEmpty()) {
                i.utterances.forEach { u ->
                    val head = listOfNotNull(
                        if (o.speakerNames && u.speaker != null) SpeakerLabels.display(u.speaker, i.aliases) else null,
                        if (o.timestamps) TranscriptFormatter.timestamp(u.startMs) else null,
                    ).joinToString("  ")
                    if (head.isNotEmpty()) add(PdfBlock(PdfBlock.Kind.SPEAKER, head))
                    add(PdfBlock(PdfBlock.Kind.BODY, if (o.polished) i.polished[u.wordStart] ?: u.text else u.text))
                }
            } else add(PdfBlock(PdfBlock.Kind.BODY, i.transcript.text))
        }
    }

    /**
     * Places measured blocks ([lineHeights] per block) on pages of [pageHeight]. A block continues on the next page
     * line by line; a single line taller than a page (an image) gets a page of its own. Stops at [maxPages] (truncated).
     */
    fun paginate(lineHeights: List<List<Float>>, pageHeight: Float = contentHeight, gap: Float = BLOCK_GAP, maxPages: Int = MAX_PAGES): PdfPages {
        val out = mutableListOf<PdfPlacement>()
        var page = 0
        var y = 0f
        for ((b, lines) in lineHeights.withIndex()) {
            if (lines.isEmpty()) continue
            if (y > 0f) y += gap
            var start = 0
            var runY = y
            var cur = 0
            while (cur < lines.size) {
                val h = lines[cur]
                if (y + h > pageHeight && y > 0f) {
                    if (cur > start) out += PdfPlacement(page, b, start, cur, runY)
                    page++
                    if (page >= maxPages) return PdfPages(out, maxPages, truncated = true)
                    y = 0f; start = cur; runY = 0f
                    continue
                }
                y += h
                cur++
            }
            out += PdfPlacement(page, b, start, lines.size, runY)
        }
        return PdfPages(out, page + 1, truncated = false)
    }
}
