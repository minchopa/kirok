package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.IllegalStateTransitionException
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingState.*
import io.github.stopthinkingman.kirok.data.model.RecordingStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingStateMachineTest {
    @Test
    fun happyPath() {
        val path = listOf(DETECTED, QUEUED, UPLOADING, TRANSCRIBING, TRANSCRIBED, SUMMARY_PENDING, SUMMARIZING, DONE)
        path.zipWithNext().forEach { (a, b) -> assertEquals(b, RecordingStateMachine.transition(a, b)) }
    }

    @Test
    fun filteredAndManual() {
        assertTrue(RecordingStateMachine.canTransition(DETECTED, SKIPPED))
        assertTrue(RecordingStateMachine.canTransition(SKIPPED, QUEUED))
    }

    @Test
    fun offlineBridgeKeepsSummaryPending() {
        assertTrue(RecordingStateMachine.canTransition(SUMMARIZING, SUMMARY_PENDING))
        assertTrue(RecordingStateMachine.canTransition(SUMMARY_PENDING, SUMMARY_PENDING))
        assertTrue(RecordingStateMachine.canTransition(SUMMARIZING, NEEDS_ACTION))
    }

    @Test
    fun resumeGoesStraightToPolling() {
        assertTrue(RecordingStateMachine.canTransition(QUEUED, TRANSCRIBING))
        assertTrue(RecordingStateMachine.canTransition(RETRYING, TRANSCRIBING))
        assertEquals(TRANSCRIBING, RecordingStateMachine.retryTarget(hasTranscript = false, hasInteraction = true))
        assertEquals(SUMMARY_PENDING, RecordingStateMachine.retryTarget(hasTranscript = true, hasInteraction = false))
        assertEquals(QUEUED, RecordingStateMachine.retryTarget(hasTranscript = false, hasInteraction = false))
    }

    @Test(expected = IllegalStateTransitionException::class)
    fun cannotSkipTranscription() {
        RecordingStateMachine.transition(QUEUED, DONE)
    }

    @Test
    fun illegalTransitions() {
        assertFalse(RecordingStateMachine.canTransition(DETECTED, DONE))
        assertFalse(RecordingStateMachine.canTransition(SKIPPED, TRANSCRIBING))
        assertFalse(RecordingStateMachine.canTransition(TRANSCRIBED, UPLOADING))
        assertFalse(RecordingStateMachine.canTransition(DONE, DONE))
    }

    @Test
    fun everyStateHasAnExitExceptNone() {
        RecordingState.entries.forEach { assertTrue("$it has no transitions", RecordingStateMachine.allowedFrom(it).isNotEmpty()) }
    }
}
