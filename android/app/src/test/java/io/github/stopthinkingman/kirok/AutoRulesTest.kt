package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.summaries.AutoRule
import io.github.stopthinkingman.kirok.data.summaries.AutoRules
import io.github.stopthinkingman.kirok.data.summaries.RuleIssue
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** §6.9 automatic generation rules: no back-fill, primary de-dup, caps, skipped templates, language, rate limit. */
class AutoRulesTest {
    private val caps = BridgeCapabilities(customTemplate = true, summaryLanguage = true)
    private val custom = SummaryTemplateEntity(id = 7, name = "회의록 A", instructions = "x", language = "en")
    private val customOf: (Long) -> SummaryTemplateEntity? = { if (it == 7L) custom else null }

    @Test fun recordingsTranscribedBeforeTheRuleGetNothing() {
        val rule = AutoRule(listOf("builtin:lecture"), sinceMs = 1_000)
        assertTrue(AutoRules.extras(rule, "builtin:meeting", transcribedAtMs = 999, caps = caps, customOf = customOf).isEmpty())
        assertEquals(listOf("builtin:lecture"), AutoRules.extras(rule, "builtin:meeting", 1_000, caps, customOf).map { it.key })
        assertTrue(AutoRules.extras(null, "builtin:meeting", 5_000, caps, customOf).isEmpty())
    }

    @Test fun primaryAndDuplicatesAreDroppedAndCapped() {
        val rule = AutoRule(listOf("builtin:meeting", "builtin:lecture", "builtin:lecture", "custom:7", "builtin:memo"), 0)
        val keys = AutoRules.extras(rule, "builtin:meeting", 10, caps, customOf).map { it.key }
        assertEquals(listOf("builtin:lecture", "custom:7"), keys)
        assertTrue(keys.size <= AutoRules.MAX_AUTO - 1)
        // `auto` would merge into the primary's chip: never an extra.
        assertEquals(listOf("builtin:lecture"), AutoRules.extras(AutoRule(listOf("builtin:auto", "builtin:lecture"), 0), "custom:7", 10, caps, customOf).map { it.key })
        assertEquals(1, AutoRules.usesPerRecording(AutoRule(listOf("builtin:auto"), 0), caps, customOf))
    }

    @Test fun deletedAndUnsupportedTemplatesAreSkipped() {
        val rule = AutoRule(listOf("custom:99", "custom:7", "builtin:lecture"), 0)
        assertEquals(RuleIssue.DELETED, AutoRules.issue("custom:99", caps, customOf))
        assertEquals(RuleIssue.DELETED, AutoRules.issue("garbage", caps, customOf))
        val old = BridgeCapabilities()
        assertEquals(RuleIssue.NEEDS_BRIDGE, AutoRules.issue("custom:7", old, customOf))
        assertEquals(listOf("builtin:lecture"), AutoRules.extras(rule, "builtin:meeting", 10, old, customOf).map { it.key })
        assertEquals(2, AutoRules.usesPerRecording(rule, old, customOf))
        val deleted: (Long) -> SummaryTemplateEntity? = { custom.copy(deletedAtMs = 1) }
        assertEquals(RuleIssue.DELETED, AutoRules.issue("custom:7", caps, deleted))
    }

    @Test fun folderRuleWinsOverGlobalAndEachIsCapped() {
        val global = AutoRule(listOf("builtin:lecture", "builtin:memo"), 0)
        assertEquals(listOf("builtin:lecture"), AutoRules.ruleFor(null, global)!!.keys)
        val src = WatchSourceEntity(id = 1, kind = WatchSourceEntity.KIND_MEDIASTORE, displayName = "f", cutoffMs = 0,
            extraTemplateKeys = AutoRules.encode(listOf("custom:7", "builtin:memo", "builtin:lecture"), 5, null, 3))
        assertEquals(listOf("custom:7", "builtin:memo"), AutoRules.ruleFor(src, global)!!.keys)
        assertNull(AutoRules.ruleFor(null, null))
        assertNull(AutoRules.decode("not json"))
        assertNull(AutoRules.decode(AutoRules.encode(emptyList(), 2, null, 1)))
    }

    @Test fun encodeKeepsSinceOnlyWhenKeysAreUnchanged() {
        val first = AutoRules.decode(AutoRules.encode(listOf("builtin:lecture"), 2, null, 100))!!
        assertEquals(100, first.sinceMs)
        assertEquals(100, AutoRules.decode(AutoRules.encode(listOf("builtin:lecture"), 2, first, 500))!!.sinceMs)
        assertEquals(500, AutoRules.decode(AutoRules.encode(listOf("builtin:lecture", "builtin:memo"), 2, first, 500))!!.sinceMs)
    }

    @Test fun languagePriority() {
        assertEquals("en", AutoRules.language("en", "ja", caps))
        assertEquals("ja", AutoRules.language("", "ja", caps))
        assertEquals("ja", AutoRules.language(null, "ja", caps))
        assertNull(AutoRules.language(null, "", caps))
        assertNull(AutoRules.language("en", "ja", BridgeCapabilities()))
    }

    @Test fun rateLimitedExtraRetriesOnceAfterAnHourThenFails() {
        val row = SummaryEntity(recordingId = 1, templateKey = "builtin:lecture", templateName = "강의", templateHash = "", type = "lecture",
            state = SummaryEntity.STATE_RUNNING, attempts = 1, updatedAtMs = 0)
        assertFalse(AutoRules.extraRateLimited(row))
        val waiting = SummaryPlanner.failed(row, AutoRules.RATE_LIMITED_REASON, pending = true, now = 1_000)
        assertEquals(SummaryEntity.STATE_PENDING, waiting.state)
        assertTrue(AutoRules.extraWaiting(waiting, 1_000 + AutoRules.EXTRA_RETRY_DELAY_MS - 1))
        assertFalse(AutoRules.extraWaiting(waiting, 1_000 + AutoRules.EXTRA_RETRY_DELAY_MS))
        // The second rate limit (row carries the first one's reason, even while RUNNING) fails; another failure
        // reason (e.g. an earlier timeout) does not count.
        assertTrue(AutoRules.extraRateLimited(waiting.copy(state = SummaryEntity.STATE_RUNNING, attempts = 2)))
        assertFalse(AutoRules.extraRateLimited(row.copy(attempts = 5, stateReason = "시간 초과")))
        assertFalse(AutoRules.extraWaiting(row.copy(state = SummaryEntity.STATE_PENDING), 1))
    }
}
