package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryParser
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.summaries.SummaryPlanner
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** §6.1 multi summaries, §6.2 custom templates, §6.3 notes, §6.5 evidence, §8.2 request contract. */
class SummaryV3Test {
    private val v3Caps = BridgeCapabilities(
        ask = true, mindmap = true, templates = listOf("auto", "call", "meeting", "lecture", "memo", "interview", "brief", "custom"),
        customTemplate = true, notes = true, glossary = true, evidence = true, summaryLanguage = true,
    )
    private val s = AppSettings(bridgeCapabilities = v3Caps)
    private val rec = RecordingEntity(
        id = 1, mediaUri = "u", displayName = "음성 1.m4a", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 600_000,
        dateAddedSec = 1, state = RecordingState.TRANSCRIBED,
    )
    private val weekly = SummaryTemplateEntity(id = 7, name = "주간보고", instructions = "주간보고 형식", sectionsJson = """["한 일","이슈"]""")

    // ---- template order (§3.4)
    @Test fun templateOrder() {
        val folder = IngestSamples.source(1, "Rec/").copy(defaultTemplateKey = "custom:7")
        val custom: (Long) -> SummaryTemplateEntity? = { if (it == 7L) weekly else null }
        // explicit choice wins
        assertEquals("builtin:lecture", SummaryPlanner.resolve(rec.copy(summaryTemplate = RecordingType.LECTURE), folder, s, custom).key)
        // folder default beats `call`
        assertEquals("custom:7", SummaryPlanner.resolve(rec.copy(source = RecordingSource.CALL), folder, s, custom).key)
        // deleted template / old bridge → falls through to call / global default
        assertEquals("builtin:call", SummaryPlanner.resolve(rec.copy(source = RecordingSource.CALL), folder, s) { null }.key)
        assertEquals("builtin:call", SummaryPlanner.resolve(rec.copy(source = RecordingSource.CALL), folder, AppSettings(), custom).key)
        assertEquals("builtin:brief", SummaryPlanner.resolve(rec, null, s.copy(defaultTemplate = RecordingType.BRIEF), custom).key)
        // a default the bridge doesn't know → auto
        assertEquals("builtin:auto", SummaryPlanner.resolve(rec, null, AppSettings(defaultTemplate = RecordingType.BRIEF), custom).key)
        val c = SummaryPlanner.resolve(rec, folder, s, custom)
        assertEquals("custom", c.wire)
        assertEquals("주간보고", c.name)
        assertTrue(c.hash.isNotEmpty())
    }

    @Test fun customNeedsAdvertisedBridge() {
        assertNull(SummaryPlanner.forKey("custom:7", BridgeCapabilities.LEGACY) { weekly })
        assertNull(SummaryPlanner.forKey("custom:7", v3Caps) { weekly.copy(deletedAtMs = 1) })
        assertNull(SummaryPlanner.forKey("builtin:brief", BridgeCapabilities.LEGACY) { null })
        assertEquals("builtin:meeting", SummaryPlanner.forKey("builtin:meeting", BridgeCapabilities.LEGACY) { null }?.key)
    }

    // ---- request key v3
    private fun req(transcript: String = "[00:01] 나: 안녕", notes: Boolean = false) = SummaryRequest(
        idempotencyKey = "", provider = "", fallbackOrder = listOf("agy"), template = "meeting", transcript = transcript,
        meta = SummaryMeta(titleHint = "t"), notes = if (notes) listOf(io.github.stopthinkingman.kirok.network.bridge.NoteWire("00:01", "note", "x")) else null,
    )

    @Test fun requestKeyChangesWithEveryInput() {
        val k = SummaryPlanner.requestKey("sha", req())
        assertTrue(k.startsWith("sha:v3:"))
        assertEquals(k, SummaryPlanner.requestKey("sha", req()))
        assertEquals(k, SummaryPlanner.requestKey("sha", req().copy(idempotencyKey = "other"))) // key itself excluded
        assertNotEquals(k, SummaryPlanner.requestKey("sha", req(transcript = "[00:01] 나: 안녕하세요"))) // correction
        assertNotEquals(k, SummaryPlanner.requestKey("sha", req(notes = true)))
        assertNotEquals(k, SummaryPlanner.requestKey("sha", req().copy(provider = "claude")))
        assertNotEquals(k, SummaryPlanner.requestKey("sha", req().copy(customTemplate = SummaryPlanner.customWire(weekly))))
        assertNotEquals(k, SummaryPlanner.requestKey("sha", req().copy(includeEvidence = true)))
        // template edit → different hash → different key
        assertNotEquals(SummaryPlanner.templateHash(weekly), SummaryPlanner.templateHash(weekly.copy(instructions = "다른 지침")))
        // v2 key format is unchanged for old code paths
        assertTrue(BridgeClient.idempotencyKey("sha", "meeting", "auto").contains(":v2-"))
    }

    @Test fun newFieldsAreOmittedForOldBridges() {
        val body = Json { explicitNulls = false; encodeDefaults = true }.encodeToString(SummaryRequest.serializer(), req())
        listOf("custom_template", "language", "notes", "glossary", "include_evidence", "include_mindmap").forEach {
            assertFalse("$it must not be sent", body.contains("\"$it\""))
        }
    }

    // ---- notes (§6.3)
    @Test fun notesRespectLimits() {
        val ms = (1..60).map { MomentEntity(id = it.toLong(), recordingId = 1, tMs = it * 1000L, text = "메모$it", origin = "PLAYBACK") }
        val n = SummaryPlanner.notes(ms, "전체 메모")
        assertEquals(SummaryPlanner.MAX_NOTES, n.size)
        assertEquals("", n.first().t)
        assertEquals("00:01", n[1].t)
        val big = listOf(
            MomentEntity(recordingId = 1, tMs = 0, text = "a".repeat(600), origin = "PLAYBACK"),
        ) + (1..20).map { MomentEntity(recordingId = 1, tMs = it * 1000L, photoText = "p".repeat(500), origin = "PLAYBACK") }
        val cut = SummaryPlanner.notes(big, null)
        assertTrue(cut.sumOf { it.text.length } <= SummaryPlanner.MAX_NOTES_TOTAL)
        assertEquals(500, cut.first().text.length) // per-item cap
        assertEquals("note", cut.first().kind)     // photo text is cut first
        assertEquals("mark", SummaryPlanner.notes(listOf(MomentEntity(recordingId = 1, tMs = 5, origin = "LIVE")), null).single().kind)
        // stale detection
        val h = SummaryPlanner.notesHash(n)
        assertFalse(SummaryPlanner.notesStale(h, h))
        assertTrue(SummaryPlanner.notesStale(h, SummaryPlanner.notesHash(n.drop(1))))
        assertTrue(SummaryPlanner.transcriptStale(0, 1))
        assertFalse(SummaryPlanner.transcriptStale(2, 2))
    }

    // ---- store decisions (§6.1)
    private fun row(key: String, result: String? = "{}", primary: Boolean = false, updated: Long = 0) = SummaryEntity(
        recordingId = 1, templateKey = key, templateName = key, templateHash = "", type = "meeting", state = SummaryEntity.STATE_DONE,
        resultJson = result, isPrimary = primary, updatedAtMs = updated,
    )

    @Test fun failedRegenerationKeepsPreviousResult() {
        val done = row("builtin:meeting", result = """{"title":"이전"}""")
        val f = SummaryPlanner.failed(done, "PC 꺼짐", pending = false, now = 9)
        assertEquals(SummaryEntity.STATE_FAILED, f.state)
        assertEquals(done.resultJson, f.resultJson)
        assertEquals(SummaryEntity.STATE_PENDING, SummaryPlanner.failed(done, "offline", pending = true, now = 9).state)
    }

    @Test fun autoRowsResolveAndPrimaryIsPromoted() {
        assertEquals("builtin:meeting", SummaryPlanner.autoResolvedKey("builtin:auto", RecordingType.MEETING))
        assertNull(SummaryPlanner.autoResolvedKey("builtin:brief", RecordingType.MEETING))
        assertNull(SummaryPlanner.autoResolvedKey("builtin:auto", RecordingType.CUSTOM))
        val next = SummaryPlanner.nextPrimary(listOf(row("a", updated = 5), row("b", updated = 9), row("c", result = null, updated = 20)))
        assertEquals("b", next?.templateKey)
        assertNull(SummaryPlanner.nextPrimary(listOf(row("c", result = null))))
    }

    // ---- custom result + evidence (§8.2, §6.5)
    private val customJson = """
        {"title":"주간","type":"custom","summary":"요약","keywords":["a"],
         "custom_details":{"sections":[{"heading":"한 일","items":["A","B"]},{"heading":"이슈","items":["C"]}],"action_items":["D"]},
         "evidence":[{"section":"summary","index":0,"sub":-1,"u":[3,4,4,99]},
                     {"section":"sections","index":0,"sub":1,"u":[7]},
                     {"section":"sections","index":5,"sub":0,"u":[1]},
                     {"section":"action_items","index":0,"sub":-1,"u":[2]},
                     {"section":"decisions","index":0,"sub":-1,"u":[1]},
                     {"section":"action_items","index":3,"sub":-1,"u":[1]},
                     {"section":"summary","index":0,"sub":-1,"u":[-1]}]}
    """.trimIndent()

    @Test fun customResultParsesAndRenders() {
        val r = SummaryParser.parse(customJson, RecordingType.CUSTOM, maxU = 10)
        assertEquals(RecordingType.CUSTOM, r.type)
        assertEquals(listOf("한 일", "이슈", "할 일"), r.sections().map { it.title })
        assertEquals(1, r.todoCount)
        assertTrue(r.toPlainText().contains("■ 이슈"))
        // stored and read back (Room column is JSON of SummaryResult)
        val back = Json.decodeFromString(SummaryResult.serializer(), Json.encodeToString(SummaryResult.serializer(), r))
        assertEquals(r, back)
    }

    @Test fun evidenceIsValidated() {
        val r = SummaryParser.parse(customJson, RecordingType.CUSTOM, maxU = 10)
        assertEquals(listOf(3, 4), r.evidenceFor("summary")) // 99 out of range, dup removed
        val secs = r.sections()
        assertEquals(listOf(7), r.evidenceFor(secs[0], 1))
        assertEquals(emptyList<Int>(), r.evidenceFor(secs[0], 0))
        assertEquals(listOf(2), r.evidenceFor(secs[2], 0))
        // unknown section, out-of-range index/sub, negative u: dropped
        assertEquals(3, r.evidence.size)
        // no evidence requested (old format transcript) → none kept
        assertTrue(SummaryParser.parse(customJson, RecordingType.CUSTOM).evidence.isEmpty())
        // broken evidence never fails the summary
        val broken = SummaryParser.parse("""{"title":"t","type":"meeting","summary":"s","evidence":"oops"}""", maxU = 5)
        assertTrue(broken.evidence.isEmpty())
        assertEquals("s", broken.summary)
        // old stored results (no new fields) still decode
        val old = Json { ignoreUnknownKeys = true }.decodeFromString(SummaryResult.serializer(), """{"title":"t","type":"MEETING","summary":"s"}""")
        assertNull(old.custom)
        assertTrue(old.evidence.isEmpty())
    }

    @Test fun builtinEvidenceKeysMatchBridgeFieldNames() {
        val r = SummaryParser.parse(
            """{"title":"t","type":"meeting","summary":"s","meeting_details":{"agenda_items":[{"topic":"x","points":["p"]}],"decisions":["d1","d2"],"action_items":[],"open_issues":[]},
               "evidence":[{"section":"decisions","index":1,"sub":-1,"u":[5]},{"section":"agenda_items","index":0,"sub":0,"u":[1]}]}""",
            maxU = 9,
        )
        val decisions = r.sections().single { it.key == "decisions" }
        assertEquals(listOf(5), r.evidenceFor(decisions, 1))
        assertEquals(listOf(1), r.evidenceFor(r.sections().single { it.key == "agenda_items" }, 0))
    }

    @Test fun capabilitiesParseV03Flags() {
        val caps = BridgeClient.parseCapabilities(
            Json.parseToJsonElement("""{"ask":true,"mindmap":true,"templates":["auto","custom"],"custom_template":true,"notes":true,"glossary":false,"evidence":true,"summary_language":true,"ask_multi":true,"polish":true}"""),
        )
        assertTrue(caps.customTemplate && caps.notes && caps.evidence && caps.summaryLanguage && caps.askMulti && caps.polish)
        assertFalse(caps.glossary)
        val legacy = BridgeClient.parseCapabilities(JsonPrimitive("x"))
        assertFalse(legacy.customTemplate || legacy.evidence)
        assertEquals(TemplateKey.Custom(7), TemplateKey.parse("custom:7"))
    }
}
