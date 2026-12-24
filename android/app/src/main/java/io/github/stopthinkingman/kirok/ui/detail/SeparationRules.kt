package io.github.stopthinkingman.kirok.ui.detail

import io.github.stopthinkingman.kirok.data.db.DiarizeJobEntity
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeReason
import io.github.stopthinkingman.kirok.data.diarize.DiarizeState
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.summaries.SummaryStart
import io.github.stopthinkingman.kirok.network.stt.DiarizeNotes
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.network.stt.ondevice.PostDiarizer

/** What the screens say about the speaker separation on this phone (spec §4.6, §4.7). */
object SeparationRules {
    enum class Action(val label: String) { GET_MODEL("화자 분리 모델 받기"), RUN("화자 분리 실행"), AGAIN("다시 나누기") }

    enum class UserWork { NAMED, ASSIGNED }

    const val NAMED = "이름을 정한 화자가 있어 다시 나눌 수 없어요. 이름을 지우면 다시 나눌 수 있어요."

    data class Line(val text: String, val action: Action? = null)

    const val RESUMMARIZE = "화자 반영해 다시 요약"
    const val OLD_SUMMARY = "화자가 없던 전사로 만든 요약"
    /** After "다시 나누기" the earlier transcript had speakers, but other ones. */
    const val OLD_SPEAKERS_SUMMARY = "지금의 화자 구분 전에 만든 요약"

    fun oldSummary(job: DiarizeJobEntity?): String = if ((job?.people ?: 0) > 0) OLD_SPEAKERS_SUMMARY else OLD_SUMMARY

    /**
     * The speaker line of a transcript without speakers. No button without word times, for the on-device engine (it has
     * its own step), without the recording, or in a build that has no separation models.
     */
    fun line(t: Transcript, job: DiarizeJobEntity?, durationMs: Long, supported: Boolean, model: ModelState, modelBytes: Long, hasAudio: Boolean): Line {
        val why = DiarizeNotes.of(t, durationMs)
        if (!supported || !PostDiarizer.eligible(t)) return Line(why)
        val state = job?.let { DiarizeState.of(it.state) }
        // The same words while it waits or runs, whichever separation it is.
        pending(job, durationMs, model, modelBytes, hasAudio)?.let { return it }
        val last = job?.takeIf { state == DiarizeState.SKIPPED || state == DiarizeState.FAILED }?.let { DiarizeReason.of(it.reason)?.text } ?: why
        return when {
            !hasAudio -> Line(last)
            model is ModelState.Failed -> Line(model.message, Action.GET_MODEL)
            model == ModelState.Absent -> Line(guide(modelBytes), Action.GET_MODEL)
            model == ModelState.WaitingWifi -> Line("Wi‑Fi에 연결되면 화자 분리 모델을 받습니다")
            model != ModelState.Ready -> Line("화자 분리 모델을 받는 중")
            else -> Line(last, Action.RUN)
        }
    }

    private fun pending(job: DiarizeJobEntity?, durationMs: Long, model: ModelState, modelBytes: Long, hasAudio: Boolean): Line? {
        val state = job?.let { DiarizeState.of(it.state) } ?: return null
        val again = job.people > 0
        val what = if (again) "${job.people}명으로 다시 나누기" else "화자 분리"
        if (state == DiarizeState.RUNNING) return Line("기기에서 ${if (again) "${job.people}명으로 다시 나누는" else "화자 분리"} 중 · 약 ${DiarizationRules.separateMinutes(durationMs)}분")
        if (state.finished || !hasAudio) return null
        return when {
            model is ModelState.Failed -> Line(model.message, Action.GET_MODEL)
            model == ModelState.Absent -> Line(guide(modelBytes), Action.GET_MODEL)
            model == ModelState.WaitingWifi -> Line("Wi‑Fi에 연결되면 화자 분리 모델을 받습니다")
            model != ModelState.Ready -> Line("화자 분리 모델을 받는 중")
            state == DiarizeState.WAIT_CHARGE -> Line(if (again) "충전기를 연결하면 ${job.people}명으로 다시 나눕니다" else "충전기를 연결하면 화자를 나눕니다")
            // Pressing the button is being in the foreground: it starts then.
            state == DiarizeState.WAIT_FOREGROUND -> Line("앱을 열어 두면 ${what}를 시작합니다", if (again) null else Action.RUN)
            else -> Line("${what}를 기다리는 중")
        }
    }

    /**
     * "다시 나누기" of a transcript whose speakers were found on this phone. Null: nothing to show, because the speakers came
     * from elsewhere or the user has assigned them by hand. Names alone say how to get the button back, unless something
     * else would still be in the way. While one waits or runs there is only its state.
     */
    fun again(
        t: Transcript, job: DiarizeJobEntity?, durationMs: Long, supported: Boolean, model: ModelState, modelBytes: Long, hasAudio: Boolean, user: UserWork?,
    ): Line? {
        if (!supported || !PostDiarizer.again(t)) return null
        val j = job?.takeIf { it.people > 0 }
        if (user == UserWork.ASSIGNED) return null
        if (user == UserWork.NAMED && hasAudio) return Line(NAMED)
        pending(j, durationMs, model, modelBytes, hasAudio)?.let { return it }
        if (!hasAudio) return Line("원본 녹음이 없어 화자를 다시 나눌 수 없습니다")
        val failed = j?.takeIf { DiarizeState.of(it.state).let { s -> s == DiarizeState.SKIPPED || s == DiarizeState.FAILED } }
        if (failed != null) return Line("다시 나누지 못해 전 결과를 그대로 두었습니다 · ${DiarizeReason.of(failed.reason)?.text ?: DiarizeReason.FAILED.text}", Action.AGAIN)
        return Line("화자 수가 실제와 다른가요?", Action.AGAIN)
    }

    /** The first number offered: people are joined more often than split. */
    fun suggested(speakers: Int): Int = (speakers + 1).coerceIn(DiarizeJobs.PEOPLE)

    fun againText(durationMs: Long): String =
        "고른 사람 수로 이 기기에서 다시 나눕니다. 약 ${DiarizationRules.separateMinutes(durationMs)}분 걸리고, 끝날 때까지 지금 화자는 그대로입니다."
    const val AGAIN_SUMMARY = "이미 만든 요약은 바뀌지 않아 화자가 다를 수 있습니다. 끝난 뒤 ‘$RESUMMARIZE’을 누르면 새로 만듭니다."

    fun guide(bytes: Long): String = "기기에서 화자 분리하려면 모델(약 ${megabytes(bytes)}MB)이 필요합니다"

    fun megabytes(bytes: Long): Long = ((bytes + 500_000) / 1_000_000).coerceAtLeast(1)

    const val HELD_CHARGE = "충전기를 연결하면 화자를 나눈 뒤 요약합니다"

    /** The status of a summary that waits for the speakers, null when none does. No minutes while the separation cannot start. */
    fun held(state: RecordingState, job: DiarizeJobEntity?, durationMs: Long): String? =
        if (state != RecordingState.SUMMARY_PENDING || job == null || !job.holdSummary || job.summaryReleased) null
        else when (DiarizeState.of(job.state)) {
            DiarizeState.WAIT_CHARGE -> HELD_CHARGE
            DiarizeState.WAIT_FOREGROUND -> SummaryStart.HELD
            else -> "${SummaryStart.HELD} · 약 ${DiarizationRules.separateMinutes(durationMs)}분"
        }

    /** [line] over the text; the charger is asked for once, and the status above does it while the summary waits too. */
    fun withoutSpeakersYet(line: String, job: DiarizeJobEntity?): String =
        if (job != null && held(RecordingState.SUMMARY_PENDING, job, 0) == HELD_CHARGE) "아직 화자를 나누지 않았습니다" else line

    /** The summary was made before the speakers were there. */
    fun withoutSpeakers(inputRev: Int, hasResult: Boolean, speakersRev: Int?): Boolean = hasResult && speakersRev != null && inputRev < speakersRev

    fun speakersRev(job: DiarizeJobEntity?): Int? = job?.speakersRev

}
