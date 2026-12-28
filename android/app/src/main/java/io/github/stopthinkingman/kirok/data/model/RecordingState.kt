package io.github.stopthinkingman.kirok.data.model

/**
 * Processing state machine for a single recording.
 *
 * DETECTED → SKIPPED (filtered)
 *          → QUEUED → UPLOADING → TRANSCRIBING → TRANSCRIBED
 *                                                  → SUMMARY_PENDING → SUMMARIZING → DONE
 * Failures: RETRYING (automatic backoff) / NEEDS_ACTION (user must act).
 */
enum class RecordingState(val labelKo: String) {
    DETECTED("감지됨"),
    SKIPPED("건너뜀"),
    QUEUED("대기"),
    UPLOADING("업로드 중"),
    TRANSCRIBING("전사 중"),
    TRANSCRIBED("전사 완료"),
    SUMMARY_PENDING("요약 대기"),
    SUMMARIZING("요약 중"),
    DONE("완료"),
    RETRYING("재시도 대기"),
    NEEDS_ACTION("조치 필요");

    val isInProgress: Boolean
        get() = this == UPLOADING || this == TRANSCRIBING || this == SUMMARIZING

    val isWaiting: Boolean
        get() = this == DETECTED || this == QUEUED || this == RETRYING || this == SUMMARY_PENDING

    /** Has a transcript available to read/search. */
    val hasTranscript: Boolean
        get() = this == TRANSCRIBED || this == SUMMARY_PENDING || this == SUMMARIZING || this == DONE
}

class IllegalStateTransitionException(val from: RecordingState, val to: RecordingState) :
    IllegalStateException("Illegal recording state transition: $from → $to")

object RecordingStateMachine {
    private val transitions: Map<RecordingState, Set<RecordingState>> = mapOf(
        RecordingState.DETECTED to setOf(RecordingState.SKIPPED, RecordingState.QUEUED),
        // A skipped (or pre-install) recording can be processed manually.
        RecordingState.SKIPPED to setOf(RecordingState.QUEUED),
        RecordingState.QUEUED to setOf(
            RecordingState.UPLOADING, RecordingState.RETRYING, RecordingState.NEEDS_ACTION,
            // Resume: an interaction already exists, go straight to polling.
            RecordingState.TRANSCRIBING,
            // v3 upload gate: the folder was paused/removed or its cut-off moved → back to "미처리" (§3.3).
            RecordingState.SKIPPED,
        ),
        RecordingState.UPLOADING to setOf(
            RecordingState.TRANSCRIBING, RecordingState.RETRYING, RecordingState.NEEDS_ACTION, RecordingState.QUEUED,
            RecordingState.SKIPPED,
        ),
        RecordingState.TRANSCRIBING to setOf(
            RecordingState.TRANSCRIBED, RecordingState.RETRYING, RecordingState.NEEDS_ACTION,
            // Nothing was said in it: no transcript and no summary.
            RecordingState.SKIPPED,
        ),
        RecordingState.TRANSCRIBED to setOf(RecordingState.SUMMARY_PENDING, RecordingState.SUMMARIZING),
        RecordingState.SUMMARY_PENDING to setOf(
            RecordingState.SUMMARIZING, RecordingState.NEEDS_ACTION, RecordingState.SUMMARY_PENDING,
        ),
        RecordingState.SUMMARIZING to setOf(
            RecordingState.DONE, RecordingState.SUMMARY_PENDING, RecordingState.RETRYING, RecordingState.NEEDS_ACTION,
        ),
        // Re-summarize or re-transcribe from a finished recording.
        RecordingState.DONE to setOf(RecordingState.SUMMARY_PENDING, RecordingState.QUEUED),
        RecordingState.RETRYING to setOf(
            RecordingState.QUEUED, RecordingState.UPLOADING, RecordingState.TRANSCRIBING,
            RecordingState.SUMMARY_PENDING, RecordingState.SUMMARIZING, RecordingState.NEEDS_ACTION,
            RecordingState.SKIPPED,
        ),
        RecordingState.NEEDS_ACTION to setOf(
            RecordingState.QUEUED, RecordingState.TRANSCRIBING, RecordingState.SUMMARY_PENDING, RecordingState.SKIPPED,
        ),
    )

    fun allowedFrom(from: RecordingState): Set<RecordingState> = transitions[from].orEmpty()

    fun canTransition(from: RecordingState, to: RecordingState): Boolean = to in allowedFrom(from)

    fun transition(from: RecordingState, to: RecordingState): RecordingState {
        if (!canTransition(from, to)) throw IllegalStateTransitionException(from, to)
        return to
    }

    /**
     * "Retry" button target: where a failed recording should go back to.
     * If a transcript already exists we only redo the summary.
     */
    fun retryTarget(hasTranscript: Boolean, hasInteraction: Boolean): RecordingState = when {
        hasTranscript -> RecordingState.SUMMARY_PENDING
        hasInteraction -> RecordingState.TRANSCRIBING
        else -> RecordingState.QUEUED
    }
}
