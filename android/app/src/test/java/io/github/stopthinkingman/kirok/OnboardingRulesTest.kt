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
    private val none = ChecklistFacts(audioGranted = false, batteryUnrestricted = false, bridgeConfigured = false, hasTranscribedRecording = false, speakerModel = false, voiceNames = false)

    @Test fun `fresh install shows every item undone`() {
        val rows = ChecklistRules.rows(none, emptySet())
        assertEquals(ChecklistItem.entries, rows.map { it.item })
        assertTrue(rows.none { it.done })
        assertTrue(ChecklistRules.visible(rows, hidden = false))
    }

    @Test fun `facts auto-check their items`() {
        val rows = ChecklistRules.rows(ChecklistFacts(true, true, true, true, true, true), emptySet()).associate { it.item to it.done }
        assertTrue(rows[ChecklistItem.AUDIO_PERMISSION]!!)
        assertTrue(rows[ChecklistItem.BATTERY]!!)
        assertTrue(rows[ChecklistItem.BRIDGE]!!)
        assertTrue(rows[ChecklistItem.FIRST_RECORDING]!!)
        assertFalse("call recording can only be acknowledged", rows[ChecklistItem.CALL_RECORDING]!!)
    }

    @Test fun `manual ack allows skipping bridge but never grants permission`() {
        val acked = ChecklistItem.entries.map { it.wire }.toSet()
        val rows = ChecklistRules.rows(none, acked).associate { it.item to it.done }
        assertTrue(rows[ChecklistItem.CALL_RECORDING]!!)
        assertTrue(rows[ChecklistItem.BATTERY]!!)
        assertTrue(rows[ChecklistItem.FIRST_RECORDING]!!)
        assertFalse(rows[ChecklistItem.AUDIO_PERMISSION]!!)
        assertTrue(rows[ChecklistItem.BRIDGE]!!)
    }

    @Test fun `card hides when hidden or all done`() {
        val all = ChecklistRules.rows(ChecklistFacts(true, true, true, true, true, true), setOf(ChecklistItem.CALL_RECORDING.wire))
        assertFalse(ChecklistRules.visible(all, hidden = false))
        assertEquals(7 to 7, ChecklistRules.progress(all))
        assertFalse(ChecklistRules.visible(ChecklistRules.rows(none, emptySet()), hidden = true))
    }

    @Test fun `the battery line stays while the limits are on, whatever was hidden or ticked`() {
        val rows = ChecklistRules.rows(none, emptySet())
        val ticked = ChecklistRules.rows(none, setOf(ChecklistItem.BATTERY.wire))
        assertFalse("the card asks already", ChecklistRules.batteryLine(rows, hidden = false, unrestricted = false))
        assertTrue(ChecklistRules.batteryLine(rows, hidden = true, unrestricted = false))
        assertTrue(ChecklistRules.batteryLine(ticked, hidden = false, unrestricted = false))
        assertFalse(ChecklistRules.batteryLine(rows, hidden = true, unrestricted = true))
    }

    @Test fun `speaker model row is checked by the models, can be skipped and is hidden without them`() {
        fun row(ready: Boolean?, acked: Set<String> = emptySet()) =
            ChecklistRules.rows(none.copy(speakerModel = ready), acked).firstOrNull { it.item == ChecklistItem.SPEAKER_MODEL }?.done
        assertEquals(false, row(false))
        assertEquals(true, row(true))
        assertEquals(true, row(false, setOf(ChecklistItem.SPEAKER_MODEL.wire)))
        assertEquals(null, row(null))
    }

    @Test fun `names row is checked by the switch and can be skipped`() {
        fun row(on: Boolean, acked: Set<String> = emptySet()) =
            ChecklistRules.rows(none.copy(voiceNames = on), acked).first { it.item == ChecklistItem.VOICE_NAMES }.done
        assertEquals(listOf(false, true, true), listOf(row(false), row(true), row(false, setOf(ChecklistItem.VOICE_NAMES.wire))))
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
