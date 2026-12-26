@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.stopthinkingman.kirok.ui.detail

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

import io.github.stopthinkingman.kirok.data.calendar.CalendarDraft
import io.github.stopthinkingman.kirok.data.calendar.CalendarDraftRules
import io.github.stopthinkingman.kirok.data.calendar.CalendarEntry
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.util.CalendarIntents

/** Calendar draft from a to-do or from an event without a date: editable title, time hint, date and all-day/time choice. */
@Composable
fun CalendarDraftSheet(draft: CalendarDraft, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val key = draft.key
    var title by rememberSaveable(key) { mutableStateOf(draft.title) }
    var dateEpochDay by rememberSaveable(key) { mutableStateOf(draft.date?.toEpochDay()) }
    var allDay by rememberSaveable(key) { mutableStateOf(draft.time == null) }
    var timeMinutes by rememberSaveable(key) { mutableStateOf(draft.time?.let { it.hour * 60 + it.minute } ?: (9 * 60)) }
    var showDate by rememberSaveable(key) { mutableStateOf(false) }
    var showTime by rememberSaveable(key) { mutableStateOf(false) }
    var launchError by rememberSaveable(key) { mutableStateOf<String?>(null) }
    val date = dateEpochDay?.let(LocalDate::ofEpochDay)
    val time = LocalTime.of(timeMinutes / 60, timeMinutes % 60)
    GtBottomSheet(onDismiss, "일정 초안") {
        OutlinedTextField(title, { title = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("제목") })
        draft.hint?.let { Text(it, color = Gt.colors.textSecondary, style = Gt.type.caption) }
        OutlinedButton({ showDate = true }, Modifier.fillMaxWidth()) {
            Text(date?.let { "날짜 $it" } ?: "날짜 선택")
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("종일", Modifier.weight(1f))
            GtSwitch(allDay, { allDay = it })
        }
        if (!allDay) {
            OutlinedButton({ showTime = true }, Modifier.fillMaxWidth()) {
                Text("시작 시각 ${"%02d:%02d".format(time.hour, time.minute)}")
            }
            Text("길이 ${CalendarDraftRules.durationText(draft.durationMin)}", style = Gt.type.caption, color = Gt.colors.textSecondary)
        }
        launchError?.let { Text(it, color = Gt.colors.textRed, style = Gt.type.caption) }
        GtButton(
            "캘린더에서 열기",
            {
                val d = date ?: return@GtButton
                if (title.isNotBlank()) {
                    when (CalendarIntents.launch(
                        context, CalendarEntry.of(title.trim(), allDay, d, if (allDay) null else time, ZoneId.systemDefault(), draft.durationMin, draft.description),
                        clipLabel = if (draft.isEvent) "일정" else "할 일",
                    )) {
                        CalendarIntents.LaunchResult.Started, CalendarIntents.LaunchResult.CopiedTitle -> {
                            launchError = null
                            onDismiss()
                        }
                        CalendarIntents.LaunchResult.Failed ->
                            launchError = "캘린더 앱을 열지 못했어요. 제목을 복사하지 못했습니다. 다시 시도해 주세요."
                    }
                }
            },
            Modifier.fillMaxWidth(),
            enabled = title.isNotBlank() && date != null,
        )
        Text("${if (draft.description.isEmpty()) "제목, 날짜, 시각만" else "제목, 날짜, 시각, 메모와 말한 시간만"} 캘린더 앱으로 보냅니다. 저장은 캘린더 앱에서 직접 해 주세요.", style = Gt.type.caption, color = Gt.colors.textSecondary)
    }
    if (showDate) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = date?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                TextButton(
                    {
                        state.selectedDateMillis?.let {
                            dateEpochDay = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                        }
                        showDate = false
                    },
                    enabled = state.selectedDateMillis != null,
                ) { Text("확인") }
            },
            dismissButton = { TextButton({ showDate = false }) { Text("취소") } },
        ) { DatePicker(state) }
    }
    if (showTime) {
        val is24Hour = DateFormat.is24HourFormat(context)
        val state = rememberTimePickerState(initialHour = time.hour, initialMinute = time.minute, is24Hour = is24Hour)
        AlertDialog(
            onDismissRequest = { showTime = false },
            confirmButton = {
                TextButton({
                    timeMinutes = state.hour * 60 + state.minute
                    showTime = false
                }) { Text("확인") }
            },
            dismissButton = { TextButton({ showTime = false }) { Text("취소") } },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) { TimePicker(state) }
            },
        )
    }
}
