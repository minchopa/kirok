package io.github.stopthinkingman.kirok.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
import io.github.stopthinkingman.kirok.data.calendar.CalendarEntry

/**
 * Opens the calendar app's "new event" screen (ACTION_INSERT), filled with a [CalendarEntry]: title, begin, end, all-day
 * and, for an event of a summary, its note and spoken time as the description. Never the recording's title, the speakers
 * or the transcript. No calendar permissions and no result handling; the user saves it in the calendar app.
 */
object CalendarIntents {
    fun insertEventIntent(entry: CalendarEntry): Intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI).apply {
        entry.extras().forEach { (key, v) ->
            when (v) {
                is String -> putExtra(key, v)
                is Long -> putExtra(key, v)
                is Boolean -> putExtra(key, v)
                else -> error("not an extra: $key")
            }
        }
    }

    sealed class LaunchResult {
        object Started : LaunchResult()
        /** No calendar app took it; only the title was copied to the clipboard. */
        object CopiedTitle : LaunchResult()
        /** Opening failed and the clipboard fallback also failed; an open draft sheet stays and shows an error. */
        object Failed : LaunchResult()
    }

    /** Starts the calendar app; when it cannot be opened, copies only the title (fixed label) and reports the outcome. */
    fun launch(context: Context, entry: CalendarEntry, clipLabel: String = "할 일"): LaunchResult {
        val intent = insertEventIntent(entry)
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
            cm.setPrimaryClip(ClipData.newPlainText(clipLabel, entry.title))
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
