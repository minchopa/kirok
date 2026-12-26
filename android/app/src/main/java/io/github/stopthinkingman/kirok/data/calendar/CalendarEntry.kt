package io.github.stopthinkingman.kirok.data.calendar

import android.provider.CalendarContract
import io.github.stopthinkingman.kirok.data.model.SummaryEvent
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * What the calendar app's "new event" screen is filled with. [description] holds only the note and the spoken time of
 * a summary's event; a to-do has none. Never the transcript, the recording's title or the speakers.
 */
data class CalendarEntry(val title: String, val allDay: Boolean, val beginMs: Long, val endMs: Long, val description: String = "") {
    /** Extras of ACTION_INSERT. A to-do (no description) sends the four it always sent. */
    fun extras(): Map<String, Any> = buildMap {
        put(CalendarContract.Events.TITLE, title)
        put(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
        put(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
        put(CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
        if (description.isNotEmpty()) put(CalendarContract.Events.DESCRIPTION, description)
    }

    companion object {
        fun of(
            title: String, allDay: Boolean, date: LocalDate, time: LocalTime?, zone: ZoneId, durationMin: Long = 60, description: String = "",
        ): CalendarEntry {
            val (begin, end) = if (allDay) CalendarDraftRules.allDayRangeMs(date, date, zone)
            else CalendarDraftRules.timedRangeMs(date, time ?: LocalTime.of(9, 0), zone, durationMin)
            return CalendarEntry(title, allDay, begin, end, description)
        }

        /** Null without a date: the user picks one first. */
        fun of(e: SummaryEvent, zone: ZoneId): CalendarEntry? {
            val date = e.day ?: return null
            val last = e.lastDay ?: date
            val start = e.startTime ?: return CalendarDraftRules.allDayRangeMs(date, last, zone).let { (begin, end) ->
                CalendarEntry(e.title, true, begin, end, description(e))
            }
            val (begin, oneHour) = CalendarDraftRules.timedRangeMs(date, start, zone)
            // Without an end time the last day ends an hour after the time the first one started.
            val end = e.endTime?.let { CalendarDraftRules.timedRangeMs(last, it, zone).first } ?: CalendarDraftRules.timedRangeMs(last, start, zone).second
            // An end that is not after the start is not taken for the next day: one hour.
            return CalendarEntry(e.title, false, begin, if (end > begin) end else oneHour, description(e))
        }

        fun description(e: SummaryEvent): String = listOf(e.note, e.said).filter { it.isNotEmpty() }.joinToString("\n")
    }
}

/** What the draft sheet starts with. [key] tells two drafts apart. */
data class CalendarDraft(
    val key: String, val title: String, val hint: String?, val date: LocalDate?, val time: LocalTime?,
    val durationMin: Long = 60, val description: String = "", val isEvent: Boolean = false,
) {
    companion object {
        fun ofTodo(itemText: String): CalendarDraft {
            val due = CalendarDraftRules.dueHint(itemText)
            return CalendarDraft(itemText, CalendarDraftRules.title(itemText), due?.let { "기한: $it" }, CalendarDraftRules.dueDate(due), null)
        }

        /** An event without a date: what is known of the time is filled in. */
        fun ofEvent(e: SummaryEvent): CalendarDraft {
            val start = e.startTime
            val minutes = e.endTime?.let { end -> start?.let { java.time.Duration.between(it, end).toMinutes() } }
            return CalendarDraft(
                e.line, e.title, e.said.ifEmpty { null }?.let { "말한 시간: $it" }, e.day, start,
                minutes?.takeIf { it > 0 } ?: 60, CalendarEntry.description(e), isEvent = true,
            )
        }
    }
}
