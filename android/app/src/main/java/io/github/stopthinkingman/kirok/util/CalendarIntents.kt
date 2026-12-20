package io.github.stopthinkingman.kirok.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import io.github.stopthinkingman.kirok.data.calendar.CalendarDraftRules
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Calendar draft intents (v0.9.0): ACTION_INSERT with ONLY title, begin, end and all-day extras. Never adds a
 * description, location, attendees, recording title or transcript. No calendar permissions and no result handling.
 */
object CalendarIntents {
    fun insertEventIntent(
        title: String, allDay: Boolean, date: LocalDate, time: LocalTime?, zone: ZoneId, durationMin: Long = 60,
    ): Intent {
        val (begin, end) = if (allDay) CalendarDraftRules.allDayRangeUtcMs(date)
        else CalendarDraftRules.timedRangeMs(date, time ?: LocalTime.of(9, 0), zone, durationMin)
        return Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI).apply {
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
        }
    }

    sealed class LaunchResult {
        object Started : LaunchResult()
        /** No calendar app handled the intent; only the title was copied to the clipboard. */
        object CopiedTitle : LaunchResult()
        /** Opening failed and the clipboard fallback also failed: keep the draft sheet open and show an error. */
        object Failed : LaunchResult()
    }

    /** Starts the calendar app; when it cannot be opened, copies only the title (fixed label) and reports the outcome. */
    fun launch(
        context: Context, title: String, allDay: Boolean, date: LocalDate, time: LocalTime?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): LaunchResult {
        val intent = insertEventIntent(title, allDay, date, time, zone)
        try {
            context.startActivity(intent)
            return LaunchResult.Started
        } catch (e: ActivityNotFoundException) {
            // Fall through to the clipboard fallback.
        } catch (e: SecurityException) {
            // Launcher/calendar permission refusal is handled the same way.
        } catch (e: Exception) {
            // Any other launch refusal must not crash the draft sheet.
        }
        val copied = runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            cm.setPrimaryClip(ClipData.newPlainText("할 일", title))
            true
        }.getOrDefault(false)
        if (copied) {
            Toast.makeText(context, "캘린더 앱을 찾지 못해 제목을 복사했어요", Toast.LENGTH_SHORT).show()
            return LaunchResult.CopiedTitle
        }
        Toast.makeText(context, "캘린더 앱을 열지 못했어요", Toast.LENGTH_SHORT).show()
        return LaunchResult.Failed
    }
}
