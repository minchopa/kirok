package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.settings.BackupGroups
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes.Window
import io.github.stopthinkingman.kirok.ui.settings.SettingsSection
import io.github.stopthinkingman.kirok.ui.settings.SettingsStack
import io.github.stopthinkingman.kirok.ui.settings.SettingsSub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPanesTest {
    private fun full(w: Float, h: Float) = SettingsPanes.listPane(Window(0f, w, w, h))

    @Test fun `phones and folded foldables have one pane, also on their side`() {
        for ((w, h) in listOf(360f to 780f, 412f to 915f, 443f to 994f, 393f to 960f)) {
            assertNull("$w", full(w, h))
            assertNull("$h", full(h, w))
        }
    }

    /** The settings of a Samsung phone on the same unfolded display, measured in a picture 2000 px wide. */
    @Test fun `an unfolded foldable has the proportions of the phone's own settings`() {
        for ((w, h) in listOf(1085f to 814f, 814f to 1085f, 690f to 829f, 852f to 883f)) {
            val p = full(w, h)!!
            fun at(px: Int, dp: Float) = assertEquals("$w: $px", px / 2000f, dp / w, .001f)
            at(820, p.width + SettingsPanes.DETAIL_MARGIN)
            at(62, p.rowStart)
            at(95, p.rowStart + p.inset)
            at(760, p.rowEnd)
            at(727, p.rowEnd - p.inset)
            at(741, p.cardEnd)
            if (w > 810f) { at(187, p.searchStart); at(634, p.searchStart + p.searchWidth) }
        }
    }

    @Test fun `on a big tablet the list stops growing`() {
        assertEquals(480f, full(1280f, 800f)!!.width, .01f)
        assertEquals(480f, full(1600f, 1000f)!!.width, .01f)
        assertEquals(381.6f, full(960f, 600f)!!.width, .01f)
    }

    @Test fun `in split screen the own window decides`() {
        assertNull(SettingsPanes.listPane(Window(0f, 353f, 707f, 823f)))
        assertNull(SettingsPanes.listPane(Window(0f, 640f - 8, 1280f, 800f)))
        assertEquals(full(707f, 823f), SettingsPanes.listPane(Window(0f, 707f, 707f, 823f)))
    }

    @Test fun `everything in the list stays inside its pane at every width`() {
        var w = SettingsPanes.MIN_WIDTH
        while (w < 1600f) {
            val p = full(w, 800f)!!
            assertTrue("$w", p.rowStart + p.inset >= 16f && p.rowEnd <= p.width && p.rowEnd - p.rowStart >= 220f && w - p.width >= 300f)
            assertTrue("$w", p.searchStart >= p.rowStart && p.searchStart + p.searchWidth <= p.rowEnd)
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
        val names = SettingsSection.entries.map { it.route } + SettingsSub.entries.map { it.route } + "list"
        assertEquals(names.size, names.toSet().size)
    }

    @Test fun `the two backup categories of older versions lead to their part of the one there is now`() {
        for ((old, group) in listOf("drive-backup" to BackupGroups.DRIVE, "pc-file-backup" to BackupGroups.PC, "backup" to null)) {
            assertEquals(SettingsSection.BACKUP, SettingsSection.of(old))
            assertEquals(SettingsSection.BACKUP to group, SettingsSection.ofPath("settings/$old"))
        }
        assertNull(SettingsSection.of("gone"))
        assertNull(SettingsSection.ofPath("backup"))
        assertEquals(1, SettingsSection.entries.count { "백업" in it.title })
    }
}
