package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.correct.CorrectItem
import io.github.stopthinkingman.kirok.data.correct.CorrectRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import io.github.stopthinkingman.kirok.network.bridge.GlossaryWire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** M3 AI 보정 pure rules. Every sentence is made up. */
class CorrectRulesTest {
    /** The bridge's vector file (repository-relative): the app and Go must give exactly the same results. */
    private fun vectorFile(): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null) {
            val f = File(d, "bridge/internal/correct/testdata/validate_vectors.json")
            if (f.isFile) return f
            d = d.parentFile
        }
        error("validate_vectors.json not found")
    }

    @Test fun sharedVectorsMatchTheBridge() {
        val vs = Json.parseToJsonElement(vectorFile().readText()).jsonArray
        assertTrue(vs.size >= 20)
        for (v in vs) {
            val o = v.jsonObject
            val name = o["name"]!!.jsonPrimitive.content
            val sent = o["utterances"]!!.jsonArray.map {
                val u = it.jsonObject
                CorrectItem(u["u"]!!.jsonPrimitive.int, 0, u["text"]!!.jsonPrimitive.content)
            }
            val nameOnly = (o["name_only"]?.jsonPrimitive?.booleanOrNull) == true
            val got = CorrectRules.validateRaw(sent, o["raw"]!!.jsonPrimitive.content, nameOnly)
            val want = o["want"]!!.jsonObject
            if (want["error"]!!.jsonPrimitive.boolean) {
                assertNull(name, got)
                continue
            }
            val wantItems = (want["corrections"] as JsonArray).map {
                val c = it.jsonObject
                CorrectionWire(
                    c["u"]!!.jsonPrimitive.int, c["from"]!!.jsonPrimitive.content, c["to"]!!.jsonPrimitive.content,
                    c["kind"]!!.jsonPrimitive.content, c["confidence"]!!.jsonPrimitive.content, c["reason"]!!.jsonPrimitive.content,
                )
            }
            assertEquals(name, wantItems, got)
        }
    }

    @Test fun expandMakesOneGuessPerOccurrenceWithCaps() {
        fun c(from: String, to: String) = CorrectionWire(0, from, to, "name", "high", "")
        assertEquals(listOf(0), CorrectRules.expand(5, "벨로나 출시", listOf(c("벨로나", "벨로라"))).map { it.nth })
        val many = CorrectRules.expand(5, "벨로나 벨로나 벨로나 벨로나 회의", listOf(c("벨로나", "벨로라")))
        assertEquals("at most 3 per item", listOf(0, 1, 2), many.map { it.nth })
        assertTrue(many.all { it.wordStart == 5 && it.to == "벨로라" })
        val cap = CorrectRules.expand(0, "가가 가가 가가 나나 나나 다다", listOf(c("가가", "가요"), c("나나", "나요"), c("다다", "다요")))
        assertEquals("at most 5 per utterance, in order", listOf("가가", "가가", "가가", "나나", "나나"), cap.map { it.from })
        assertTrue(CorrectRules.expand(0, "다른 글", listOf(c("벨로나", "벨로라"))).isEmpty())
    }

    private fun u(n: Int, text: String) = EffectiveUtterance(
        n = n, speaker = "A", originalSpeaker = "A", startMs = n * 1000L, endMs = n * 1000L + 500,
        wordStart = n * 10, wordEnd = n * 10 + 2, text = text, originalText = text, textEdited = false, speakerEdited = false,
    )

    @Test fun batchesFollowThePolishLimitsAndSkipBlank() {
        val list = (0 until 85).map { u(it, " 회의 내용 $it ") } + u(85, "   ") + u(86, "가".repeat(5990)) + u(87, "끝")
        val b = CorrectRules.batches(list)
        assertEquals(listOf(40, 40, 5, 2), b.map { it.size })
        assertEquals("회의 내용 0", b[0][0].text) // trimmed like the bridge
        assertTrue(b.flatten().none { it.text.isBlank() })
        assertEquals(10, b[0][1].wordStart)
    }

    @Test fun idempotencyKeyChangesWithTextAndGlossary() {
        val a = listOf(CorrectItem(0, 0, "벨로나 출시"))
        val k = CorrectRules.idempotencyKey("sha", a, null)
        assertTrue(k.startsWith("sha:correct-v1:"))
        assertEquals(k, CorrectRules.idempotencyKey("sha", a, null))
        assertNotEquals(k, CorrectRules.idempotencyKey("sha", listOf(CorrectItem(0, 0, "벨로라 출시")), null))
        assertNotEquals(k, CorrectRules.idempotencyKey("sha", a, listOf(GlossaryWire("벨로라", listOf("벨로나")))))
        assertNotEquals(k, CorrectRules.idempotencyKey("other", a, null))
    }

    @Test fun buttonStatesAndMessages() {
        val p = CorrectRules.Progress(2, 5, 0, 0)
        assertEquals(CorrectRules.Button.Hidden, CorrectRules.button(false, true, true, null))
        assertEquals(CorrectRules.Button.Disabled("PC 브리지를 연결하면 사용할 수 있어요"), CorrectRules.button(true, false, false, null))
        assertEquals(CorrectRules.Button.Disabled("PC 브리지를 업데이트하면 사용할 수 있어요"), CorrectRules.button(true, true, false, null))
        assertEquals(CorrectRules.Button.Running("AI 보정 받는 중 2/5"), CorrectRules.button(true, true, true, p))
        assertEquals(CorrectRules.Button.Ready, CorrectRules.button(true, true, true, null))
        assertEquals("추측 3건을 받았습니다 · 확인하고 수락한 것만 반영됩니다", CorrectRules.doneMessage(CorrectRules.Progress(5, 5, 3, 0)))
        assertEquals("고칠 만한 곳을 찾지 못했습니다", CorrectRules.doneMessage(CorrectRules.Progress(5, 5, 0, 0)))
        assertEquals(
            "추측 3건을 받았습니다 · 확인하고 수락한 것만 반영됩니다 · 2개 묶음은 검증에 실패해 건너뛰었습니다",
            CorrectRules.doneMessage(CorrectRules.Progress(5, 5, 3, 2)),
        )
        assertTrue(CorrectRules.errorMessage("연결 끊김").startsWith("AI 보정을 멈췄습니다 · 다시 누르면 이어서 합니다 ("))
    }

    @Test fun bridge060CapabilitiesDisableTheButton() {
        // 0.6.0 health: polish but no "correct" key.
        val old = BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"polish":true,"glossary":true,"limits":{"polish_utterances":60}}"""))
        assertFalse(old.correct)
        assertEquals(CorrectRules.Button.Disabled("PC 브리지를 업데이트하면 사용할 수 있어요"), CorrectRules.button(true, true, old.correct, null))
        val now = BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"polish":true,"correct":true,"limits":{"correct_utterances":60}}"""))
        assertTrue(now.correct)
        assertEquals(CorrectRules.Button.Ready, CorrectRules.button(true, true, now.correct, null))
    }

    @Test fun acceptedAiPairsAreNotedOnceByKind() {
        val notes = CorrectRules.termNotes(listOf(
            CorrectRules.Applied("벨로나", "벨로라", "name", "ai"),
            CorrectRules.Applied("벨로나", "벨로라", "name", "ai"), // same pair at another place: once
            CorrectRules.Applied("개발 이정", "개발 일정", "homophone", "ai"),
            CorrectRules.Applied("빛소리", "노을빛소리", null, "glossary"), // already in the glossary
            CorrectRules.Applied("거야", "거야._KTEST", "other", "ai"), // M2.1 G: appended text, not a pair
        ))
        assertEquals(
            listOf(TermSuggestRules.Pair2("벨로나", "벨로라") to "ai", TermSuggestRules.Pair2("개발 이정", "개발 일정") to "edit"),
            notes,
        )
    }

    @Test fun trimMatchesGoWhitespace() {
        assertEquals("벨로나", CorrectRules.trim("\u3000\u00a0\t벨로나\u2028 "))
        assertEquals("\u001c벨로나", CorrectRules.trim("\u001c벨로나")) // not Go whitespace: stays (then dropped as control)
        assertEquals(2, CorrectRules.len("😀벨"))
    }
}
