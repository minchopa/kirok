package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.correct.CorrectRules
import io.github.stopthinkingman.kirok.data.correct.CorrectRunner
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.CorrectRequest
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** M3 runner with a fake bridge call: order, Wi-Fi pause, failed batches. Made-up text only. */
class CorrectRunnerTest {
    private fun u(n: Int, text: String) = EffectiveUtterance(
        n = n, speaker = "A", originalSpeaker = "A", startMs = n * 1000L, endMs = n * 1000L + 500,
        wordStart = n * 10, wordEnd = n * 10 + 2, text = text, originalText = text, textEdited = false, speakerEdited = false,
    )

    // 90 utterances → batches of 40, 40, 10.
    private val list = (0 until 90).map { u(it, "벨로나 회의 $it") }

    private fun answer(req: CorrectRequest): JsonElement =
        Json.parseToJsonElement("""{"corrections":[{"u":${req.utterances.first().u},"from":"벨로나","to":"벨로라","kind":"name","confidence":"high","reason":"제품"}]}""")

    @Test fun batchesGoInOrderAndEachIsStored() = runBlocking {
        val sent = mutableListOf<Int>()
        val stored = mutableListOf<Map<Int, List<CorrectionWire>>>()
        val runner = CorrectRunner(
            call = { sent += it.utterances.first().u; answer(it) },
            store = { _, hashes, items -> stored += items; assertEquals(40, maxOf(40, hashes.size)); items.values.sumOf { it.size } },
            glossary = { emptyList() },
        )
        val progress = mutableListOf<String>()
        val r = runner.run(1, "sha", list, emptyList()) { progress += "${it.doneBatches}/${it.totalBatches}" }
        assertEquals(listOf(0, 40, 80), sent)
        assertEquals(listOf("0/3", "1/3", "2/3", "3/3"), progress)
        assertEquals(3, r.received)
        assertEquals(listOf(setOf(0), setOf(400), setOf(800)), stored.map { it.keys })
    }

    @Test fun wifiPauseKeepsEarlierBatches() = runBlocking {
        var allowed = 2
        var storedBatches = 0
        val runner = CorrectRunner(
            call = { answer(it) },
            store = { _, _, _ -> storedBatches++; 1 },
            glossary = { emptyList() },
            mayBridge = { allowed-- > 0 },
        )
        try {
            runner.run(1, "sha", list, emptyList())
            fail("expected PausedForWifi")
        } catch (e: CorrectRunner.PausedForWifi) {
            assertEquals(2, e.progress.doneBatches)
            assertEquals(2, e.progress.received)
        }
        assertEquals("finished batches stay saved", 2, storedBatches)
    }

    @Test fun failedValidationSkipsTheBatchAndCounts() = runBlocking {
        var i = 0
        val runner = CorrectRunner(
            call = {
                when (i++) {
                    0 -> Json.parseToJsonElement("""{"corrections":{}}""") // app re-check fails
                    1 -> throw BridgeException.Api(200, "invalid_output", "x") // every provider failed the bridge check
                    else -> answer(it)
                }
            },
            store = { _, _, items -> items.values.sumOf { it.size } },
            glossary = { emptyList() },
        )
        val r = runner.run(1, "sha", list, emptyList())
        assertEquals(2, r.failedBatches)
        assertEquals(1, r.received)
        assertEquals(3, r.doneBatches)
    }

    @Test fun otherErrorsStopTheRun() = runBlocking {
        val runner = CorrectRunner(call = { throw BridgeException.Api(200, "timeout", "x") }, store = { _, _, _ -> 0 }, glossary = { emptyList() })
        try { runner.run(1, "sha", list, emptyList()); fail() } catch (e: BridgeException.Api) { assertTrue(e.code == "timeout") }
    }

    @Test fun tooLongUtterancesAreCountedAndTold() = runBlocking {
        var calls = 0
        val runner = CorrectRunner(
            call = { calls++; Json.parseToJsonElement("""{"corrections":[]}""") }, store = { _, _, _ -> 0 }, glossary = { emptyList() },
        )
        val long = "가".repeat(12_001)
        // Everything skipped: nothing was checked, so "not found" would be wrong.
        val all = runner.run(1, "sha", listOf(u(0, long), u(1, long), u(2, " ")), emptyList())
        assertEquals(0, calls)
        assertEquals(2, all.skippedLong)
        assertEquals("너무 긴 발화 2개는 보내지 못했습니다", CorrectRules.doneMessage(all))
        // One skipped, the rest checked; the count is known from the first progress on.
        val seen = mutableListOf<Int>()
        val some = runner.run(1, "sha", listOf(u(0, long), u(1, "가".repeat(12_000))), emptyList()) { seen += it.skippedLong }
        assertEquals(1, calls)
        assertEquals(listOf(1, 1), seen)
        assertEquals("고칠 만한 곳을 찾지 못했습니다 · 너무 긴 발화 1개는 보내지 못했습니다", CorrectRules.doneMessage(some))
        assertEquals(
            "2개 묶음은 검증에 실패해 건너뛰었습니다 · 너무 긴 발화 1개는 보내지 못했습니다",
            CorrectRules.doneMessage(CorrectRules.Progress(2, 2, 0, 2, 1)),
        )
    }
}
