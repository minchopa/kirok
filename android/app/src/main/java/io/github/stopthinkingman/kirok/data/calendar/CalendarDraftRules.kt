package io.github.stopthinkingman.kirok.data.calendar

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Pure rules for turning a summary to-do line into a calendar draft (title, due hint and time ranges). */
object CalendarDraftRules {
    private const val MAX_TITLE = 100
    private val DATE_DASH = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")
    private val DATE_DOT = Regex("""^(\d{4})\.(\d{2})\.(\d{2})$""")

    /**
     * Splits the parser-produced task line into (main body, trailing meta group). The meta group is recognised only
     * when the last balanced parentheses group starts with 담당:/기한:, so parentheses inside an owner name or in the
     * task body do not leak metadata into the calendar title.
     */
    private fun splitMeta(itemText: String): Pair<String, String?> {
        val t = itemText.trim()
        if (!t.endsWith(")")) return t to null
        var depth = 0
        var open = -1
        for (i in t.length - 1 downTo 0) {
            when (t[i]) {
                ')' -> depth++
                '(' -> { depth--; if (depth == 0) { open = i; break } }
            }
        }
        if (open < 0) return t to null
        val inside = t.substring(open + 1, t.length - 1).trim()
        if (!inside.startsWith("담당:") && !inside.startsWith("기한:")) return t to null
        return t.substring(0, open).trim() to inside
    }

    /** Top-level comma segments of a metadata group (commas inside nested parentheses stay in their segment). */
    private fun metaSegments(meta: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (i in meta.indices) {
            when (meta[i]) {
                '(' -> depth++
                ')' -> if (depth > 0) depth--
                ',' -> if (depth == 0) { out += meta.substring(start, i).trim(); start = i + 1 }
            }
        }
        out += meta.substring(start).trim()
        return out
    }

    /** Task text without the trailing "(담당: …)" / "(기한: …)" metadata; newlines become spaces, max 100 chars. */
    fun title(itemText: String): String {
        val body = splitMeta(itemText).first
        return body.replace(Regex("""[\r\n]+"""), " ").trim().take(MAX_TITLE)
    }

    /** A task line taken apart: nothing of it is lost, a part of the metadata that is neither owner nor due stays in the text. */
    data class Task(val text: String, val owner: String, val due: String)

    fun task(itemText: String): Task {
        val (body, meta) = splitMeta(itemText)
        if (meta == null) return Task(body, "", "")
        val segments = metaSegments(meta)
        val owner = segments.firstOrNull { it.startsWith("담당:") }
        val due = segments.firstOrNull { it.startsWith("기한:") }
        val rest = segments - setOfNotNull(owner, due)
        return Task(body + if (rest.isEmpty()) "" else " (${rest.joinToString(", ")})",
            owner?.removePrefix("담당:")?.trim().orEmpty(), due?.removePrefix("기한:")?.trim().orEmpty())
    }

    /** The raw text after "기한: " inside the trailing metadata parentheses, or null. */
    fun dueHint(itemText: String): String? {
        val meta = splitMeta(itemText).second ?: return null
        val due = metaSegments(meta).firstOrNull { it.startsWith("기한:") } ?: return null
        return due.removePrefix("기한:").trim().takeIf { it.isNotEmpty() }
    }

    /** Only strict yyyy-MM-dd or yyyy.MM.dd dates that really exist; anything else is not guessed. */
    fun dueDate(hint: String?): LocalDate? {
        val s = hint?.trim() ?: return null
        val m = DATE_DASH.matchEntire(s) ?: DATE_DOT.matchEntire(s) ?: return null
        val (y, mo, d) = m.destructured
        return try {
            LocalDate.of(y.toInt(), mo.toInt(), d.toInt())
        } catch (e: DateTimeException) {
            null
        } catch (e: NumberFormatException) {
            null
        }
    }

    /**
     * All-day event from [first] through [last]: midnight in [zone] through midnight after the last day. Calendar apps
     * read the extras of ACTION_INSERT in the phone's zone (Google Calendar, Etar). UTC midnights, as rows of the
     * calendar provider have them, are 09:00 in Korea there, and the event got a day too many.
     */
    fun allDayRangeMs(first: LocalDate, last: LocalDate, zone: ZoneId): Pair<Long, Long> =
        first.atStartOfDay(zone).toInstant().toEpochMilli() to last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    /** Timed event in [zone], [durationMin] long (default one hour). */
    fun timedRangeMs(date: LocalDate, time: LocalTime, zone: ZoneId, durationMin: Long = 60): Pair<Long, Long> {
        val start = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
        return start to (start + durationMin * 60_000L)
    }

    /** "1시간", "1시간 30분", "45분". */
    fun durationText(min: Long): String =
        listOfNotNull((min / 60).takeIf { it > 0 }?.let { "${it}시간" }, (min % 60).takeIf { it > 0 }?.let { "${it}분" }).joinToString(" ")
}
