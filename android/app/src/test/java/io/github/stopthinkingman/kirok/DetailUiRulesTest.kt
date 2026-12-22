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

    @Test fun searchWithTranscriptSwitchesEvenWithoutTimedWords() {
        assertTrue(DetailUiRules.switchToTranscriptOnSearch("견적", hasTranscript = true))
        assertFalse(DetailUiRules.switchToTranscriptOnSearch("견적", hasTranscript = false))
        assertFalse(DetailUiRules.switchToTranscriptOnSearch("  ", hasTranscript = true))
        assertFalse(DetailUiRules.switchToTranscriptOnSearch(null, hasTranscript = true))
    }

    @Test fun askFabHidesWhileGuessViewIsOpen() {
        assertTrue(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = true, tab = 2, guessViewOpen = false))
        assertFalse(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = true, tab = 2, guessViewOpen = true))
    }

    @Test fun askFabKeepsEarlierRules() {
        assertTrue(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = true, tab = 0, guessViewOpen = false))
        assertFalse(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = true, tab = 1, guessViewOpen = false))
        assertFalse(DetailUiRules.showAskFab(hasTranscript = false, bridgeConfigured = true, tab = 0, guessViewOpen = false))
        assertFalse(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = false, tab = 2, guessViewOpen = false))
        // A stale flag from the transcript tab never hides the FAB on the summary tab.
        assertTrue(DetailUiRules.showAskFab(hasTranscript = true, bridgeConfigured = true, tab = 0, guessViewOpen = true))
    }
}
