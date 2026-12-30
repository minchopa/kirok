package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.detail.DetailUiRules
import io.github.stopthinkingman.kirok.network.stt.MaiErrors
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

    @Test fun aHitWithoutATimeOpensWhereItIs() {
        assertTrue(DetailUiRules.switchToTranscriptWithoutTime("견적", "내일까지 견적을 보내기로 했습니다"))
        assertFalse(DetailUiRules.switchToTranscriptWithoutTime("견적", "내일 만나기로 했습니다"))
        assertFalse(DetailUiRules.switchToTranscriptWithoutTime("견적", null))
        assertFalse(DetailUiRules.switchToTranscriptWithoutTime(null, "견적"))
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

    @Test fun theHintKeepsItsDistanceFromTheTabs() {
        // Text height to the room below: one line as before, two lines at the default size, three at the largest font.
        for ((text, room) in listOf(20f to 4f, 40f to 8f, 48f to 12f, 120f to 12f)) assertEquals("$text", room, DetailUiRules.hintGap(text), 0f)
    }

    @Test fun aLargeFontMovesTheQuestionOutOfTheText() {
        org.junit.Assert.assertEquals(listOf(false, false, true, true), listOf(1f, 1.3f, 1.5f, 2f).map(io.github.stopthinkingman.kirok.ui.detail.DetailUiRules::askInHeader))
    }

    @Test fun aLongReasonNeverPushesTheButtonAway() {
        val billed = MaiErrors.message(504, null, "tok-123")
        val longest = MaiErrors.message(503, """{"error":{"message":"${"why ".repeat(200)}"}}""", "tok-123")
        assertTrue(DetailUiRules.longReason(longest, 1f))
        assertFalse("fits as it is", DetailUiRules.longReason(billed, 1f))
        assertTrue(DetailUiRules.longReason(billed, 2f))
        assertFalse(DetailUiRules.longReason(MaiErrors.message(401, null, "tok-123"), 2f))
        assertFalse(DetailUiRules.longReason(null, 2f))
    }

    @Test fun aReasonIsSaidOnce() {
        val open = "아직 요약이 없습니다. 전사문 탭에서 내용을 확인할 수 있습니다."
        assertEquals("failed: the status line says it", null, DetailUiRules.noSummary(true, "MAI 서버 오류", hasTranscript = false))
        assertEquals("waiting, the transcript can be read", open, DetailUiRules.noSummary(true, "화자 분리 후 요약합니다", hasTranscript = true))
        assertEquals("no status line", "이유", DetailUiRules.noSummary(false, "이유", hasTranscript = true))
        assertEquals(open, DetailUiRules.noSummary(false, null, hasTranscript = true))
        assertEquals("아직 요약이 없습니다.", DetailUiRules.noSummary(false, null, hasTranscript = false))
    }

    @Test fun aListThatWasNotReadYetIsNotEmpty() {
        assertFalse(io.github.stopthinkingman.kirok.ui.home.HomeLists().isEmpty)
        assertTrue(io.github.stopthinkingman.kirok.ui.home.HomeLists(loaded = true).isEmpty)
    }

    @Test fun theHeaderMovesOnlyWhereTheTabWouldGetTooLittle() {
        assertFalse("a phone upright", DetailUiRules.cramped(580f, 1f))
        assertFalse("with a somewhat larger font", DetailUiRules.cramped(580f, 1.3f))
        assertTrue("on its side", DetailUiRules.cramped(190f, 1f))
        assertTrue("with the largest font", DetailUiRules.cramped(560f, 2f))
    }
}
