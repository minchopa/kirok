package io.github.stopthinkingman.kirok.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.ui.components.GtBadge
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

object Format {
    private val DATE = DateTimeFormatter.ofPattern("M월 d일 HH:mm")
    private val TIME = DateTimeFormatter.ofPattern("HH:mm")
    private val MONTH_DAY = DateTimeFormatter.ofPattern("M월 d일")
    private val YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy년 M월")

    fun date(ms: Long): String = DATE.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    /** "오늘 14:02", "어제 19:40", "12월 3일 09:10". */
    fun relative(ms: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val days = ChronoUnit.DAYS.between(t.toLocalDate(), Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate())
        return when (days) {
            0L -> "오늘 ${TIME.format(t)}"
            1L -> "어제 ${TIME.format(t)}"
            else -> DATE.format(t)
        }
    }

    fun dayOrDate(ms: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val days = ChronoUnit.DAYS.between(t.toLocalDate(), Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate())
        return when (days) { 0L -> "오늘"; 1L -> "어제"; else -> MONTH_DAY.format(t) }
    }

    /** Home date sections: 오늘 / 어제 / 이번 주 / 이번 달 / yyyy년 M월. */
    fun dateGroup(ms: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val days = ChronoUnit.DAYS.between(d, today)
        return when {
            days <= 0L -> "오늘"
            days == 1L -> "어제"
            days < 7 && d >= today.minusDays((today.dayOfWeek.value - 1).toLong()) -> "이번 주"
            d.year == today.year && d.month == today.month -> "이번 달"
            else -> YEAR_MONTH.format(d)
        }
    }

    fun recordedMs(r: RecordingEntity): Long = r.recordedAtMs ?: (r.dateAddedSec * 1000)
    fun recordedMs(r: RecordingListItem): Long = r.recordedAtMs ?: (r.dateAddedSec * 1000)

    fun duration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    fun totalDuration(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60}시간 ${m % 60}분" else "${m}분"
    }

    fun effectiveType(r: RecordingEntity): RecordingType? = effectiveType(r.type, r.source)
    fun effectiveType(r: RecordingListItem): RecordingType? = effectiveType(r.type, r.source)
    private fun effectiveType(type: RecordingType?, source: RecordingSource): RecordingType? =
        type ?: if (source == RecordingSource.CALL) RecordingType.CALL else null

    @DrawableRes
    fun typeIcon(t: RecordingType?): Int = when (t) {
        RecordingType.CALL -> GtIcons.call
        RecordingType.MEETING -> GtIcons.groups
        RecordingType.LECTURE -> GtIcons.school
        RecordingType.MEMO -> GtIcons.stickyNote
        RecordingType.INTERVIEW -> GtIcons.recordVoiceOver
        RecordingType.BRIEF -> GtIcons.bolt
        RecordingType.CUSTOM -> GtIcons.notes
        RecordingType.AUTO, null -> GtIcons.mic
    }

    /** While only the speakers are being matched nothing is sent any more, though the row is between two requests. */
    fun stateLabel(s: RecordingState, reason: String?): String =
        if (s == RecordingState.UPLOADING && reason == io.github.stopthinkingman.kirok.network.stt.MaiSplit.MATCHING) "화자 맞추는 중" else s.labelKo

    fun stateTone(s: RecordingState): Tone = when (s) {
        RecordingState.DONE -> Tone.SUCCESS
        RecordingState.NEEDS_ACTION -> Tone.ERROR
        RecordingState.SKIPPED, RecordingState.DETECTED -> Tone.NEUTRAL
        RecordingState.UPLOADING, RecordingState.TRANSCRIBING, RecordingState.SUMMARIZING -> Tone.INFO
        else -> Tone.WARNING
    }

    fun isToday(ms: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate() == LocalDate.now(zone)
}

@Composable
fun StateBadge(state: RecordingState, reason: String? = null) = GtBadge(Format.stateLabel(state, reason), Format.stateTone(state), pulsing = state.isInProgress)
