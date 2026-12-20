package io.github.stopthinkingman.kirok.ui.detail

/** Small screen-level decisions kept pure for JVM tests. */
object DetailUiRules {
    /** Jumping to a moment/highlight switches to the transcript tab only when timed words exist. */
    fun switchToTranscriptOnJump(hasTimedTranscript: Boolean): Boolean = hasTimedTranscript
}
