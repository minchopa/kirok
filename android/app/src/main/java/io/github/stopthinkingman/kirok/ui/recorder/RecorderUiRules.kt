package io.github.stopthinkingman.kirok.ui.recorder

import io.github.stopthinkingman.kirok.recorder.RecorderService.Status

/** Pure presentation rules for the Voice Memos style recorder screen (JVM tests, no Android types). */
object RecorderUiRules {
    /** "04:28.6"; past an hour "1:04:28.6". Tenths are truncated so the display never runs ahead of the audio. */
    fun timer(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val tenths = (t / 100) % 10
        val s = (t / 1000) % 60
        val m = (t / 60_000) % 60
        val h = t / 3_600_000
        return if (h > 0) "%d:%02d:%02d.%d".format(h, m, s, tenths) else "%02d:%02d.%d".format(m, s, tenths)
    }

    enum class Tone { RED, ORANGE, GRAY }
    data class Pill(val label: String, val tone: Tone)

    /** Top-right status badge; none while idle. */
    fun pill(status: Status): Pill? = when (status) {
        Status.IDLE -> null
        Status.STARTING -> Pill("준비 중", Tone.GRAY)
        Status.RECORDING -> Pill("녹음 중", Tone.RED)
        Status.PAUSED -> Pill("일시정지", Tone.ORANGE)
        Status.SAVING -> Pill("저장 중", Tone.GRAY)
    }

    fun active(status: Status) = status == Status.RECORDING || status == Status.PAUSED

    enum class Center { RECORD, STOP, BUSY }

    /** Center button: record circle while idle, rounded-square stop while recording or paused. */
    fun center(status: Status): Center = when (status) {
        Status.IDLE -> Center.RECORD
        Status.RECORDING, Status.PAUSED -> Center.STOP
        Status.STARTING, Status.SAVING -> Center.BUSY
    }

    /** Right text button: 완료 (stop and save) while recording, 취소 (leave) while idle, hidden otherwise. */
    fun trailing(status: Status): String? = when (status) {
        Status.IDLE -> "취소"
        Status.RECORDING, Status.PAUSED -> "완료"
        Status.STARTING, Status.SAVING -> null
    }

    /** One line under the timer: "12월 19일 오후 1:04 · 자동 전사 대기". */
    fun subtitle(status: Status, date: String, autoTranscribe: Boolean): String = when {
        status == Status.IDLE -> "$date · " + if (autoTranscribe) "녹음 후 자동으로 전사돼요" else "녹음 후 직접 전사할 수 있어요"
        status == Status.SAVING -> "$date · 저장하는 중"
        autoTranscribe -> "$date · 자동 전사 대기"
        else -> "$date · 저장 후 직접 전사"
    }

    /** Waveform bar height as a fraction of the half-height: square root of the peak so speech stays visible. */
    fun barFraction(level: Float): Float = kotlin.math.sqrt(level.coerceIn(0f, 1f)).coerceIn(MIN_BAR, 1f)
    const val MIN_BAR = 0.03f

    /** Bars kept for the waveform (newest last); enough for a wide tablet at 5 dp per bar. */
    const val MAX_BARS = 240

    fun append(history: List<Float>, level: Float, max: Int = MAX_BARS): List<Float> =
        (history + barFraction(level)).takeLast(max)
}
