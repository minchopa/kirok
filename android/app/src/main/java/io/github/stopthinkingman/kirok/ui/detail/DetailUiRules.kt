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
        hasTranscript && bridgeConfigured && tab != 1 && !(tab == 2 && guessViewOpen)
}
