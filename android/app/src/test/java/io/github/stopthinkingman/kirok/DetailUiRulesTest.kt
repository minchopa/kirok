package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.detail.DetailUiRules
import org.junit.Assert.assertEquals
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

    private fun press(tab: Int, open: Boolean, shown: Boolean) = DetailUiRules.pressFind(tab, open, shown)
    private val opened = DetailUiRules.FindPress(tab = 2, original = true, open = true, focus = true)

    @Test fun findButtonNeedsATranscript() {
        assertTrue(DetailUiRules.showFind(hasTranscript = true))
        assertFalse(DetailUiRules.showFind(hasTranscript = false))
    }

    @Test fun findOpensOnTheTranscriptWithFocusFromEveryTab() {
        for (tab in 0..2) assertEquals("tab $tab", opened, press(tab, open = false, shown = false))
    }

    @Test fun findLeftOpenOnAnotherTabIsShownNotClosed() {
        for (tab in 0..1) assertEquals("tab $tab", opened, press(tab, open = true, shown = false))
    }

    @Test fun findClosesOnlyWhenItIsOnScreen() {
        assertEquals(DetailUiRules.FindPress(tab = 2, original = true, open = false, focus = false), press(2, open = true, shown = true))
        assertTrue(press(2, open = true, shown = false).open)
    }

    @Test fun findLeavesTheGuessAndCleanedUpViewsForTheTranscript() {
        // Those views have no find bar, so it is never on screen there, whether or not the find was left open.
        for (open in listOf(false, true)) assertEquals("open $open", opened, press(2, open = open, shown = false))
        // Coming from another tab, a view left open there is closed as well.
        for (tab in 0..1) assertTrue("tab $tab", press(tab, open = false, shown = false).original)
    }
}
