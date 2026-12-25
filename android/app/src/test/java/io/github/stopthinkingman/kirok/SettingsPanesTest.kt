package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes.Window
import io.github.stopthinkingman.kirok.ui.settings.SettingsSection
import io.github.stopthinkingman.kirok.ui.settings.SettingsStack
import io.github.stopthinkingman.kirok.ui.settings.SettingsSub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPanesTest {
    private fun full(w: Float, h: Float) = SettingsPanes.listWidth(Window(0f, w, w, h))

    @Test fun `phones and folded foldables have one pane, also on their side`() {
        for ((w, h) in listOf(360f to 780f, 412f to 915f, 443f to 994f, 393f to 960f)) {
            assertNull("$w", full(w, h))
            assertNull("$h", full(h, w))
        }
    }

    @Test fun `an unfolded foldable has two panes that meet at the fold`() {
        for ((w, h) in listOf(673f to 841f, 690f to 829f, 707f to 823f, 852f to 883f, 1000f to 698f)) {
            assertEquals(w / 2, full(w, h)!!, .01f)
            assertEquals(h / 2, full(h, w)!!, if (h >= SettingsPanes.MIN_WIDTH) .01f else 0f)
        }
    }

    @Test fun `a tablet gives the open category more room`() {
        assertEquals(400f, full(1280f, 800f)!!, .01f)
        assertEquals(320f, full(800f, 1280f)!!, .01f)
    }

    @Test fun `in split screen the own window decides`() {
        assertNull(SettingsPanes.listWidth(Window(0f, 353f, 707f, 823f)))
        assertNull(SettingsPanes.listWidth(Window(640f, 640f - 8, 1280f, 800f)))
        // Upper or lower half: full width, the fold is still in the middle.
        assertEquals(353.5f, SettingsPanes.listWidth(Window(0f, 707f, 707f, 823f))!!, .01f)
        // Two thirds at the right of a big foldable: the fold lies too near the edge to meet there.
        val third = SettingsPanes.listWidth(Window(333f, 667f, 1000f, 900f))
        assertNotNull(third)
        assertEquals(320f, third!!, .01f)
    }

    @Test fun `no pane is ever narrower than the smallest phone allows`() {
        var w = SettingsPanes.MIN_WIDTH
        while (w < 1600f) {
            for (h in listOf(480f, 600f, 800f, 1000f, 1400f)) full(w, h)?.let {
                assertTrue("$w x $h", it >= SettingsPanes.MIN_PANE && w - it >= SettingsPanes.MIN_PANE)
            }
            w += 13f
        }
    }

    @Test fun `screens below a category open once, close one by one and are read from the saved state`() {
        val two = SettingsStack.push(SettingsStack.push("", SettingsSub.VOICES), SettingsSub.VOICE_ADD)
        assertEquals("voices,voices/add", two)
        assertEquals(two, SettingsStack.push(two, SettingsSub.VOICE_ADD))
        assertEquals(listOf(SettingsSub.VOICES), SettingsStack.read(SettingsStack.pop(two)))
        assertEquals("", SettingsStack.pop(SettingsStack.pop(two)))
        assertTrue(SettingsStack.read("").isEmpty() && SettingsStack.read("gone").isEmpty())
        // Saved state of screens and categories is kept by these names.
        val names = SettingsSection.entries.map { it.pane }.distinct() + SettingsSub.entries.map { it.route } + "list"
        assertEquals(names.size, names.toSet().size)
    }
}
