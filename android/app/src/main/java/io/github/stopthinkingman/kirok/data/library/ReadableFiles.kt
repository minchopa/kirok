package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import java.text.Normalizer
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.security.MessageDigest
import kotlinx.serialization.Serializable

/** Names of the readable files (WEB_LIBRARY_PLAN §7): safe on Windows, in Drive and in a link. */
object ReadableNames {
    const val INDEX = "index.html"
    /** With the longest ending (".html") a name stays within 150 bytes. */
    private const val MAX_BASE_BYTES = 145
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")
    // '#' and '%' are allowed in a file name but not in a link to it.
    private const val FORBIDDEN = "\\/:*?\"<>|#%"

    /** Uid → name without an ending. No two are the same, also where upper and lower case are not told apart. */
    fun assign(docs: List<Triple<String, String, String>>): Map<String, String> {
        val taken = mutableSetOf(INDEX.substringBeforeLast('.'))
        val out = LinkedHashMap<String, String>()
        for ((uid, recordedAt, title) in docs.sortedBy { it.first }) {
            val name = generateSequence(8) { it + 4 }.takeWhile { it <= uid.length }.map { base(recordedAt, title, uid.take(it)) }
                .first { taken.add(it.lowercase()) }
            out[uid] = name
        }
        return out
    }

    fun base(recordedAt: String, title: String, id: String): String {
        val stamp = STAMP.format(OffsetDateTime.parse(recordedAt))
        val end = " [$id]"
        val room = MAX_BASE_BYTES - stamp.length - 1 - end.length
        return "$stamp ${cut(clean(title), room).ifEmpty { "녹음" }}$end"
    }

    fun clean(title: String): String {
        val sb = StringBuilder()
        Normalizer.normalize(title, Normalizer.Form.NFC).codePoints().forEach { c ->
            when (Character.getType(c).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> sb.append(' ')
                else -> if (c < 128 && c.toChar() in FORBIDDEN) sb.append(' ') else sb.appendCodePoint(c)
            }
        }
        return sb.toString().replace(Regex(" +"), " ").trim { it == '.' || it == ' ' }
    }

    private fun cut(s: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < s.length) {
            val c = s.codePointAt(end)
            bytes += when { c < 0x80 -> 1; c < 0x800 -> 2; c < 0x10000 -> 3; else -> 4 }
            if (bytes > maxBytes) break
            end += Character.charCount(c)
        }
        return s.substring(0, end).trimEnd('.', ' ')
    }
}

/** A document as Markdown. What was said or typed stays text: no HTML, link, picture or code comes out of it. */
object ReadableMarkdown {
    private val DATE = DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm")
    private const val SPECIAL = "\\`*_[]#|$^"
    private val BULLET = Regex("[-*•+] +(?=\\S)")
    private val NUMBER = Regex("(\\d{1,9})([.)])(?=\\s|$)")
    private val BOLD = Regex("\\\\\\*\\\\\\*(?=\\S)(.+?)(?<=\\S)\\\\\\*\\\\\\*")

    fun render(d: LibraryDoc): String = buildString {
        fun head(level: Int, text: String) { appendLine(); appendLine("#".repeat(level) + " " + inline(text)); appendLine() }
        appendLine("# " + inline(d.title)); appendLine()
        appendLine(listOf(DATE.format(OffsetDateTime.parse(d.recordedAt)), d.durationMs.takeIf { it > 0 }?.let(TranscriptFormatter::timestamp).orEmpty(),
            d.typeLabel, d.counterpart, d.folder).filter { it.isNotBlank() }.joinToString(" · ") { inline(it) })
        if (d.tags.isNotEmpty()) { appendLine(); appendLine("태그: " + d.tags.joinToString(", ") { inline(it) }) }
        d.summaries.forEach { s ->
            head(2, if (d.summaries.size == 1) "요약" else "요약 · ${s.name}")
            if (s.oneLiner.isNotBlank()) { appendLine("한 줄 결론: " + inline(s.oneLiner)); appendLine() }
            append(block(s.summary))
            if (s.todos.isNotEmpty()) {
                head(3, "할 일")
                s.todos.forEach { t ->
                    val more = listOf(t.owner, t.due).filter { it.isNotBlank() }.joinToString(", ")
                    appendLine("- [${if (t.done) "x" else " "}] " + inline(t.text) + if (more.isEmpty()) "" else " (${inline(more)})")
                }
            }
            if (s.events.isNotEmpty()) {
                head(3, "일정")
                s.events.forEach { e -> appendLine("- " + listOf(e.title, time(e), e.place).filter { it.isNotBlank() }.joinToString(" · ") { inline(it) }) }
            }
            s.sections.forEach { sec -> head(3, sec.heading); sec.items.forEach { appendLine("- " + inline(it)) } }
        }
        if (d.note.isNotBlank()) { head(2, "메모"); append(block(d.note)) }
        if (d.transcript.isNotEmpty()) {
            head(2, "전사문")
            val timed = d.transcript.any { it.t > 0 || it.speaker.isNotEmpty() }
            d.transcript.forEach { l ->
                appendLine(listOf(if (timed) "\\[${TranscriptFormatter.timestamp(l.t)}\\]" else "", if (l.speaker.isEmpty()) "" else "**${inline(l.speaker)}**", inline(l.text))
                    .filter { it.isNotEmpty() }.joinToString(" "))
                appendLine()
            }
        }
    }.trimEnd() + "\n"

    private fun time(e: DocEvent): String {
        if (e.date.isEmpty()) return e.said.ifEmpty { e.time }
        val from = listOf(e.date, e.time).filter { it.isNotEmpty() }.joinToString(" ")
        val to = listOf(e.endDate, e.endTime).filter { it.isNotEmpty() }.joinToString(" ")
        return if (to.isEmpty()) from else "$from ~ $to"
    }

    /** Several lines: their breaks, lists and bold text stay. */
    fun block(text: String): String = text.lines().joinToString("") { raw ->
        val line = raw.trim()
        val bullet = BULLET.matchAt(line, 0)
        when {
            line.isEmpty() -> "\n"
            bullet != null -> "- " + bold(inline(line.substring(bullet.value.length))) + "\n"
            // Two spaces: a line break.
            else -> bold(inline(line)) + "  \n"
        }
    }.trimEnd() + "\n"

    private fun bold(escaped: String) = BOLD.replace(escaped, "**$1**")

    /** One line of text with nothing in it that Markdown or HTML would read. */
    fun inline(text: String): String {
        val sb = StringBuilder()
        text.codePoints().forEach { c ->
            val type = Character.getType(c).toByte()
            when {
                c == '<'.code -> sb.append("&lt;")
                c == '>'.code -> sb.append("&gt;")
                c == '&'.code -> sb.append("&amp;")
                c < 128 && c.toChar() in SPECIAL -> sb.append('\\').append(c.toChar())
                c == '\n'.code || c == '\t'.code || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR -> sb.append(' ')
                type == Character.CONTROL || type == Character.SURROGATE || c in 0x202A..0x202E || c in 0x2066..0x2069 -> Unit
                else -> sb.appendCodePoint(c)
            }
        }
        // An address stays text: neither "https://" nor "www." is there to be made a link.
        val s = sb.toString().trim().replace("~~", "\\~\\~").replace("://", ":\\//").replace(WWW, "$1\\\\.")
        return when {
            s.startsWith("-") || s.startsWith("+") || s.startsWith(":") || s.startsWith("=") -> "\\" + s
            else -> NUMBER.matchAt(s, 0)?.let { it.groupValues[1] + "\\" + s.substring(it.groupValues[1].length) } ?: s
        }
    }

    private val WWW = Regex("(www)\\.", RegexOption.IGNORE_CASE)
}

/** The viewer as the build puts it into the assets (`bridge/internal/web/assets`). */
class ViewerFiles(html: String, js: String, css: String) {
    // A browser reads a line break as "\n" whatever the file has, and the hash is made of what it reads.
    private val js = js.replace("\r\n", "\n").replace('\r', '\n')
    private val css = css.replace("\r\n", "\n").replace('\r', '\n')
    private val policy = "default-src 'none'; script-src '${hash(this.js)}'; style-src '${hash(this.css)}'; img-src data:; base-uri 'none'; form-action 'none'"
    private val head: String
    private val tail: String
    /** Changes with the viewer: pages made with another one are made again. */
    val version: String = io.github.stopthinkingman.kirok.util.Hashing.sha256Hex(html + "\u0000" + js + "\u0000" + css).take(16)

    init {
        require(!CLOSES.containsMatchIn(js) && !CLOSES.containsMatchIn(css)) { "viewer closes its own element" }
        val body = BODY.find(html.replace(SCRIPT, ""))?.groupValues ?: error("viewer has no body")
        val root = ROOT.find(html)?.groupValues?.get(1).orEmpty()
        head = "<!DOCTYPE html>\n<html$root>\n<head>\n<meta charset=\"utf-8\">\n<meta http-equiv=\"Content-Security-Policy\" content=\"$policy\">\n" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">\n<meta name=\"referrer\" content=\"no-referrer\">\n" +
            "<meta name=\"color-scheme\" content=\"light dark\">\n<style>${this.css}</style>\n"
        tail = "</head>\n<body${body[1]}>${body[2].trimEnd()}\n"
    }

    fun doc(d: LibraryDoc): String = page(d.title, LibraryJson.encodeToString(DocPage.serializer(), DocPage(doc = d)))

    fun index(items: List<DocItem>, generatedAt: String): String =
        page("키록", LibraryJson.encodeToString(IndexPage.serializer(), IndexPage(generatedAt = generatedAt, items = items)))

    private fun page(title: String, data: String) =
        "$head<title>${text(title)}</title>\n$tail<script type=\"application/json\" id=\"kirok-data\">${json(data)}</script>\n<script>$js</script>\n</body>\n</html>\n"

    @Serializable
    private data class DocPage(val mode: String = "doc", val doc: LibraryDoc, val index: String = ReadableNames.INDEX)

    @Serializable
    private data class IndexPage(
        val mode: String = "index", @kotlinx.serialization.SerialName("generated_at") val generatedAt: String, val items: List<DocItem>,
    )

    companion object {
        private val CLOSES = Regex("</(script|style)|<!--", RegexOption.IGNORE_CASE)
        private val SCRIPT = Regex("<script\\b[^>]*>.*?</script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val BODY = Regex("<body([^>]*)>(.*?)</body\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val ROOT = Regex("<html([^>]*)>", RegexOption.IGNORE_CASE)

        fun hash(text: String): String = "sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

        /** JSON that cannot end the element it stands in. */
        fun json(s: String): String = buildString(s.length + 64) {
            for (c in s) when (c) {
                '<', '>', '&', '\u2028', '\u2029' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }

        fun text(s: String): String = s.filterNot { it.isISOControl() || it in "\u2028\u2029" }.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
