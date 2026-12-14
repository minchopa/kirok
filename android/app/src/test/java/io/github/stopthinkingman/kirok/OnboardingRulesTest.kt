package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.home.ChecklistFacts
import io.github.stopthinkingman.kirok.ui.home.ChecklistItem
import io.github.stopthinkingman.kirok.ui.home.ChecklistRules
import io.github.stopthinkingman.kirok.ui.onboarding.KeyRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingRulesTest {
    private val none = ChecklistFacts(audioGranted = false, batteryUnrestricted = false, bridgeConfigured = false, hasTranscribedRecording = false)

    @Test fun `fresh install shows every item undone`() {
        val rows = ChecklistRules.rows(none, emptySet())
        assertEquals(ChecklistItem.entries, rows.map { it.item })
        assertTrue(rows.none { it.done })
        assertTrue(ChecklistRules.visible(rows, hidden = false))
    }

    @Test fun `facts auto-check their items`() {
        val rows = ChecklistRules.rows(ChecklistFacts(true, true, true, true), emptySet()).associate { it.item to it.done }
        assertTrue(rows[ChecklistItem.AUDIO_PERMISSION]!!)
        assertTrue(rows[ChecklistItem.BATTERY]!!)
        assertTrue(rows[ChecklistItem.BRIDGE]!!)
        assertTrue(rows[ChecklistItem.FIRST_RECORDING]!!)
        assertFalse("call recording can only be acknowledged", rows[ChecklistItem.CALL_RECORDING]!!)
    }

    @Test fun `manual ack completes manual items but never permission or bridge`() {
        val acked = ChecklistItem.entries.map { it.wire }.toSet()
        val rows = ChecklistRules.rows(none, acked).associate { it.item to it.done }
        assertTrue(rows[ChecklistItem.CALL_RECORDING]!!)
        assertTrue(rows[ChecklistItem.BATTERY]!!)
        assertTrue(rows[ChecklistItem.FIRST_RECORDING]!!)
        assertFalse(rows[ChecklistItem.AUDIO_PERMISSION]!!)
        assertFalse(rows[ChecklistItem.BRIDGE]!!)
    }

    @Test fun `card hides when hidden or all done`() {
        val all = ChecklistRules.rows(ChecklistFacts(true, true, true, true), setOf(ChecklistItem.CALL_RECORDING.wire))
        assertFalse(ChecklistRules.visible(all, hidden = false))
        assertEquals(5 to 5, ChecklistRules.progress(all))
        assertFalse(ChecklistRules.visible(ChecklistRules.rows(none, emptySet()), hidden = true))
    }

    @Test fun `key format warns but stays loose`() {
        val typical = "AIza" + "x".repeat(35)
        assertFalse(KeyRules.looksUnusual(typical))
        assertFalse(KeyRules.looksUnusual(""))
        assertTrue(KeyRules.looksUnusual("AIza xyz" + "x".repeat(30)))
        assertTrue(KeyRules.looksUnusual("short"))
        assertTrue(KeyRules.looksUnusual(typical + "!"))
        assertEquals(typical, KeyRules.clean("  \"$typical\"\n"))
    }
}
