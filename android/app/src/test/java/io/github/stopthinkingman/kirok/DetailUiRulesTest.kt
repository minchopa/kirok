package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.detail.DetailUiRules
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailUiRulesTest {
    @Test fun jumpSwitchesTabOnlyWithTimedTranscript() {
        assertTrue(DetailUiRules.switchToTranscriptOnJump(true))
        assertFalse(DetailUiRules.switchToTranscriptOnJump(false))
    }
}
