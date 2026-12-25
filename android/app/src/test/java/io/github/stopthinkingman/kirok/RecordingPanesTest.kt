package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.home.RecordingPanes
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes.Window
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPanesTest {
    private fun full(w: Float, h: Float) = Window(0f, w, w, h)

    @Test fun `the line between the panes is where the settings have it`() {
        // Unfolded foldables upright and turned, tablets, two thirds of a tablet.
        for (w in listOf(full(673f, 841f), full(750f, 820f), full(841f, 673f), full(800f, 1280f), full(1280f, 800f), Window(427f, 853f, 1280f, 800f))) {
            val panes = RecordingPanes.of(w)!!
            assertEquals("$w", SettingsPanes.listWidth(w)!!, panes.list, 0f)
            assertTrue("$w", panes.shared)
        }
    }

    @Test fun `cards of the list and a recording start and end where those of the settings do`() {
        for (w in listOf(full(673f, 841f), full(750f, 820f), full(1280f, 800f))) {
            val panes = RecordingPanes.of(w)!!
            val settings = SettingsPanes.listPane(w)!!
            assertEquals("$w", settings.rowStart + settings.inset, panes.start + RecordingPanes.OWN_MARGIN, .01f)
            assertEquals("$w", settings.cardEnd, panes.list - panes.end, .01f)
            assertEquals("$w", w.shared * SettingsPanes.DETAIL_START, panes.list - panes.widen + RecordingPanes.OWN_MARGIN, .01f)
        }
    }

    @Test fun `a folded phone and a narrow window have one pane`() {
        for (w in listOf(full(360f, 800f), full(411f, 914f), Window(0f, 375f, 750f, 820f), full(599f, 900f))) assertNull("$w", RecordingPanes.of(w))
    }

    @Test fun `a window too small for the panes of the settings keeps the list it had`() {
        // A phone on its side, and a window of a tablet between the two limits.
        for (w in listOf(full(800f, 360f), full(914f, 411f), Window(0f, 620f, 1280f, 800f))) {
            assertNull("$w", SettingsPanes.listWidth(w))
            val panes = RecordingPanes.of(w)!!
            assertEquals(RecordingPanes.Panes(320f, 0f, 16f, 0f, false), panes)
            assertFalse(panes.shared)
        }
    }
}
