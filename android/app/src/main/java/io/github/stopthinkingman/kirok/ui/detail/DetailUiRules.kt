package io.github.stopthinkingman.kirok.ui.detail

import io.github.stopthinkingman.kirok.data.search.SearchHits
import io.github.stopthinkingman.kirok.data.search.SearchQuery

/** Small screen-level decisions kept pure for JVM tests. */
object DetailUiRules {
    /** Jumping to a moment/highlight switches to the transcript tab only when timed words exist. */
    fun switchToTranscriptOnJump(hasTimedTranscript: Boolean): Boolean = hasTimedTranscript

    /** A search hit with a transcript (even one without word timings) opens the transcript tab with find. */
    fun switchToTranscriptOnSearch(query: String?, hasTranscript: Boolean): Boolean =
        !query.isNullOrBlank() && hasTranscript

    /** A hit that names no time: in the transcript when that has none, else in the summary, a note or the title. */
    fun switchToTranscriptWithoutTime(query: String?, transcript: String?): Boolean =
        !query.isNullOrBlank() && transcript != null && SearchHits.find(
            SearchQuery.tokens(query), null, null, null, listOf(0L to transcript), timed = false, summary = null, note = null, extra = null,
        ) != null

    /**
     * The "✦ AI에게 질문" FAB floats over the bottom-right corner; the guess review view keeps its
     * "추측 모두 수락/거절" bar there, so the FAB hides while that view is open (it has its own back to the transcript).
     */
    fun showAskFab(hasTranscript: Boolean, bridgeConfigured: Boolean, tab: Int, guessViewOpen: Boolean): Boolean =
        hasTranscript && bridgeConfigured && tab != 1 && !(tab == TRANSCRIPT_TAB && guessViewOpen)

    /** From here on the FAB is wider than half of a small screen and covers the text: the question moves into the header. */
    fun askInHeader(fontScale: Float): Boolean = fontScale >= 1.5f

    /** Less than this between the app bar and the player: header and status may not take it all. */
    const val CRAMPED_DP = 400

    /** [heightDp] at this font is that little: the header goes up with the tab below it instead of standing still. */
    fun cramped(heightDp: Float, fontScale: Float): Boolean = heightDp / fontScale < CRAMPED_DP

    /** A status reason of this length at this font takes the button first and scrolls, as on a low screen. */
    fun longReason(reason: String?, fontScale: Float): Boolean = (reason?.length ?: 0) * fontScale > 100

    /**
     * The line in place of a missing summary. The status line above says why already ([statusShown]); said twice it looks
     * like two messages. Null: nothing to add.
     */
    fun noSummary(statusShown: Boolean, reason: String?, hasTranscript: Boolean): String? = when {
        !statusShown && !reason.isNullOrBlank() -> reason
        hasTranscript -> "아직 요약이 없습니다. 전사문 탭에서 내용을 확인할 수 있습니다."
        statusShown -> null
        else -> "아직 요약이 없습니다."
    }

    /**
     * Room (dp) under the hint chip whose text is [textDp] high. A chip lower than its 48 dp touch area has part of that
     * area as space around it, a chip of two or more lines has not: the gap to the tabs is 12 dp either way.
     */
    fun hintGap(textDp: Float): Float = 12f - (48f - textDp.coerceIn(32f, 48f)) / 2

    const val TRANSCRIPT_TAB = 2
    const val FIND_LABEL = "전사문에서 찾기"

    /** The magnifier in the app bar: only when there is text to search. */
    fun showFind(hasTranscript: Boolean): Boolean = hasTranscript

    /**
     * Where a press of the magnifier leads. [original]: leave the guess or cleaned-up view for the transcript itself,
     * the only view with a find bar. [focus]: the find field takes the focus (keyboard) once it is on screen.
     */
    data class FindPress(val tab: Int, val original: Boolean, val open: Boolean, val focus: Boolean)

    /**
     * Closes only a find bar the user can see. [barShown] is false on another tab and while the guess or the cleaned-up
     * view covers the transcript: there the press brings the transcript and its find bar up.
     */
    fun pressFind(tab: Int, open: Boolean, barShown: Boolean): FindPress {
        val close = tab == TRANSCRIPT_TAB && open && barShown
        return FindPress(TRANSCRIPT_TAB, original = true, open = !close, focus = !close)
    }
}
