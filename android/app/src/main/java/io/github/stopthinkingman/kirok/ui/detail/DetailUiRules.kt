package io.github.stopthinkingman.kirok.ui.detail

/** Small screen-level decisions kept pure for JVM tests. */
object DetailUiRules {
    /** Jumping to a moment/highlight switches to the transcript tab only when timed words exist. */
    fun switchToTranscriptOnJump(hasTimedTranscript: Boolean): Boolean = hasTimedTranscript

    /** A search hit with a transcript (even one without word timings) opens the transcript tab with find. */
    fun switchToTranscriptOnSearch(query: String?, hasTranscript: Boolean): Boolean =
        !query.isNullOrBlank() && hasTranscript

    /**
     * The "✦ AI에게 질문" FAB floats over the bottom-right corner; the guess review view keeps its
     * "추측 모두 수락/거절" bar there, so the FAB hides while that view is open (it has its own back to the transcript).
     */
    fun showAskFab(hasTranscript: Boolean, bridgeConfigured: Boolean, tab: Int, guessViewOpen: Boolean): Boolean =
        hasTranscript && bridgeConfigured && tab != 1 && !(tab == TRANSCRIPT_TAB && guessViewOpen)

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
