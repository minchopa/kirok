package io.github.stopthinkingman.kirok.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

/**
 * One appointment of a summary (bridge 0.8.0, `events`), in the bridge's field names. "" = not known. Only made by
 * [parse], so [date] and [endDate] are real days, [start] and [end] real times, and [endDate] is after [date].
 */
@Serializable
data class SummaryEvent(
    val title: String,
    val date: String = "",
    val start: String = "",
    val end: String = "",
    @SerialName("end_date") val endDate: String = "",
    /** The time as it was said in the recording. */
    @SerialName("when") val said: String = "",
    val note: String = "",
) {
    val day: LocalDate? get() = day(date)
    val lastDay: LocalDate? get() = day(endDate)
    val startTime: LocalTime? get() = time(start)
    val endTime: LocalTime? get() = time(end)

    /** The end as shown: not when it is before the start of the same day (the calendar gets one hour then). */
    private val shownEnd: String get() = if (lastDay != null || start < end) end else ""

    /** "2027년 1월 15일 (금) 14:00~15:00"; without a date what was said, or "" when nothing is known. */
    val timeText: String
        get() {
            val d = day ?: return said.ifEmpty { start }
            val last = lastDay
            val from = "${d.year}년 ${dayText(d)}" + if (start.isEmpty()) "" else " $start"
            if (last == null) return from + if (shownEnd.isEmpty()) "" else "~$shownEnd"
            return "$from ~ " + (if (last.year != d.year) "${last.year}년 " else "") + dayText(last) + if (shownEnd.isEmpty()) "" else " $shownEnd"
        }

    /** One line for sharing, export and search. */
    val line: String get() = listOf(title, timeText, note).filter { it.isNotEmpty() }.joinToString(" · ")

    fun toJson(): JsonObject = buildJsonObject {
        put("title", title); put("date", date); put("start", start); put("end", end); put("end_date", endDate)
        put("when", said); put("note", note)
    }

    companion object {
        const val MAX = 20
        const val MAX_TITLE = 100
        const val MAX_SAID = 100
        const val MAX_NOTE = 300
        private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")
        private val TIME = Regex("""([01]\d|2[0-3]):[0-5]\d""")

        /** Whatever is broken is left out by itself: a field, an item or the whole list. Never throws. */
        fun parse(e: JsonElement?): List<SummaryEvent> = (e as? JsonArray).orEmpty().asSequence().mapNotNull(::item).take(MAX).toList()

        private fun item(e: JsonElement): SummaryEvent? {
            val o = e as? JsonObject ?: return null
            fun field(key: String, max: Int = Int.MAX_VALUE): String {
                val s = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().replace(Regex("\\s+"), " ").trim()
                return if (s.codePointCount(0, s.length) <= max) s else s.substring(0, s.offsetByCodePoints(0, max)).trim()
            }
            val title = field("title", MAX_TITLE).ifEmpty { return null }
            val date = field("date").takeIf { day(it) != null }.orEmpty()
            val start = field("start").takeIf { time(it) != null }.orEmpty()
            return SummaryEvent(
                title, date, start,
                end = field("end").takeIf { start.isNotEmpty() && time(it) != null }.orEmpty(),
                // Both are yyyy-MM-dd, so the text compares like the days.
                endDate = field("end_date").takeIf { date.isNotEmpty() && day(it) != null && it > date }.orEmpty(),
                said = field("when", MAX_SAID), note = field("note", MAX_NOTE),
            )
        }

        private fun day(s: String): LocalDate? =
            if (!DAY.matches(s)) null else try { LocalDate.parse(s) } catch (e: DateTimeException) { null }

        private fun time(s: String): LocalTime? = if (TIME.matches(s)) LocalTime.parse(s) else null

        private fun dayText(d: LocalDate) = "${d.monthValue}월 ${d.dayOfMonth}일 (${WEEK.getValue(d.dayOfWeek)})"
        private val WEEK = DayOfWeek.entries.zip("월화수목금토일".toList()).toMap()
    }
}

/** Stored events go through [SummaryEvent.parse] again, so broken ones never hide the summary they are part of. */
internal object StoredEvents : JsonTransformingSerializer<List<SummaryEvent>>(ListSerializer(SummaryEvent.serializer())) {
    override fun transformDeserialize(element: JsonElement): JsonElement = JsonArray(SummaryEvent.parse(element).map { it.toJson() })
}
