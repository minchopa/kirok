package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.components.PLAYBACK_SPEEDS
import io.github.stopthinkingman.kirok.ui.components.PlayerBarRules
import io.github.stopthinkingman.kirok.ui.components.speedLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The speed ("1.0x") has its whole width on every screen and with every font. */
class PlayerBarRulesTest {
    @Test fun `the speed always fits`() {
        for (width in 280..1200 step 4) for (font in listOf(.85f, 1f, 1.3f, 1.5f, 2f)) for (time in listOf("00:00 / 02:00", "1:00:00 / 10:00:00"))
            for (speed in PLAYBACK_SPEEDS.map(::speedLabel)) for (mark in listOf(true, false)) for (moments in listOf(true, false)) {
                val l = PlayerBarRules.layout(width.toFloat(), font, time, speed, mark, moments)
                val chip = 28 + speed.length * 8.5f * font
                val buttons = 164 + (if (mark) 48 else 0)
                val room = when {
                    l.oneRow -> { assertTrue("$width", width - 32 - buttons - (if (moments) 48 else 0) >= 2 * l.side); l.side.toFloat() }
                    l.speedAbove -> width - 32f - 48f
                    else -> width - 32f - buttons
                }
                assertTrue("$width dp, font $font, $speed: $room < $chip", room >= chip)
            }
    }

    @Test fun `wide screens keep one row`() {
        assertEquals(PlayerBarRules.Layout(oneRow = true, side = 96, speedAbove = false), PlayerBarRules.layout(600f, 1f, "00:00 / 02:00", "1.0x", mark = true, moments = false))
        // The narrower pane of a tablet, where "1.0x" was cut to "1".
        assertEquals(false, PlayerBarRules.layout(400f, 1f, "00:00 / 02:00", "1.0x", mark = true, moments = false).oneRow)
    }
}
