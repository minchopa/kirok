package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.PolishedUtteranceEntity
import io.github.stopthinkingman.kirok.data.polish.PolishItem
import io.github.stopthinkingman.kirok.data.polish.PolishRules
import io.github.stopthinkingman.kirok.data.polish.QuickPolish
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.PolishRequest
import io.github.stopthinkingman.kirok.network.bridge.PolishUtteranceWire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** §6.4 정리본 / §8.4 polish (2-2): batching, resume, ratio validation, hash-bound display, on-device quick polish. */
class PolishTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().apply { start() } }
    @After fun tearDown() = runCatching { server.shutdown() }.let { }

    private fun u(n: Int, text: String) = EffectiveUtterance(n, "1", "1", n * 1000L, n * 1000L + 900, n * 3, n * 3 + 3, text, text, false, false)

    @Test fun `batches cap at 40 utterances and 6000 chars`() {
        val many = (0 until 100).map { u(it, "가나다") }
        val b = PolishRules.batches(many, emptyList())
        assertEquals(listOf(40, 40, 20), b.map { it.size })
        val long = (0 until 10).map { u(it, "가".repeat(1500)) }
        val b2 = PolishRules.batches(long, emptyList())
        assertTrue(b2.all { batch -> batch.sumOf { it.text.length } <= PolishRules.BATCH_CHARS })
        assertEquals(10, b2.sumOf { it.size })
        // An utterance longer than the bridge limit is never sent (stays original).
        assertTrue(PolishRules.batches(listOf(u(0, "가".repeat(12001))), emptyList()).isEmpty())
    }

    @Test fun `resume skips utterances polished from the same text, redoes edited ones`() {
        val list = (0 until 5).map { u(it, "원문 $it") }
        val done = list.take(3).map { PolishedUtteranceEntity(9, it.wordStart, "정리 ${it.n}", PolishRules.sourceHash(it.text)) }
        assertEquals(listOf(3, 4), PolishRules.batches(list, done).flatten().map { it.u })
        // Utterance 1 corrected afterwards → its hash differs → polished again, and shown as original meanwhile.
        val edited = list.toMutableList().also { it[1] = it[1].copy(text = "고친 문장 1", textEdited = true) }
        assertEquals(listOf(1, 3, 4), PolishRules.batches(edited, done).flatten().map { it.u })
        val shown = PolishRules.display(edited, done)
        assertEquals(listOf(true, false, true, false, false), shown.map { it.polished })
        assertEquals("고친 문장 1", shown[1].text)
        assertEquals("정리 0", shown[0].text)
    }

    @Test fun `validation requires the exact utterance set and 30 to 120 percent length`() {
        val sent = listOf(PolishItem(1, 3, "어 그니까 저희가 저희가 생각한 거는 이겁니다"), PolishItem(2, 6, "네"))
        val ok = PolishRules.validate(sent, listOf(PolishUtteranceWire(1, "저희가 생각한 것은 이겁니다"), PolishUtteranceWire(2, "네.")))
        assertEquals(mapOf(1 to "저희가 생각한 것은 이겁니다", 2 to "네."), ok)
        // missing utterance, unknown number, duplicate
        assertNull(PolishRules.validate(sent, listOf(PolishUtteranceWire(1, "저희가 생각한 것은 이겁니다"))))
        assertNull(PolishRules.validate(sent, listOf(PolishUtteranceWire(1, "저희가 생각한 것은"), PolishUtteranceWire(7, "네."))))
        assertNull(PolishRules.validate(sent, listOf(PolishUtteranceWire(1, "저희가 생각한 것"), PolishUtteranceWire(1, "저희가"), PolishUtteranceWire(2, "네"))))
        // summarised away (< 30 %) or padded (> 120 %) → the whole batch is dropped
        assertNull(PolishRules.validate(sent, listOf(PolishUtteranceWire(1, "이겁니다"), PolishUtteranceWire(2, "네."))))
        val long = "가".repeat(100)
        assertFalse(PolishRules.ratioOk(long, "가".repeat(121)))
        assertTrue(PolishRules.ratioOk(long, "가".repeat(120)))
        assertTrue(PolishRules.ratioOk(long, "가".repeat(30)))
        assertFalse(PolishRules.ratioOk(long, "가".repeat(29)))
        assertFalse(PolishRules.ratioOk("네", ""))
    }

    @Test fun `idempotency key is stable per batch content`() {
        val a = listOf(PolishItem(1, 3, "x"), PolishItem(2, 6, "y"))
        assertEquals(PolishRules.idempotencyKey("sha", a), PolishRules.idempotencyKey("sha", a.toList()))
        assertTrue(PolishRules.idempotencyKey("sha", a) != PolishRules.idempotencyKey("sha", a.take(1)))
    }

    @Test fun `quick polish drops sentence-edge fillers and repeated words, keeps meaning words`() {
        assertEquals("저희가 생각한 거는 이겁니다.", QuickPolish.clean("어 음 저희가 저희가 생각한 거는 이겁니다."))
        assertEquals("그 사람이 왔어요. 내일 봬요.", QuickPolish.clean("그 사람이 왔어요. 음, 내일 봬요 어."))
        assertEquals("음", QuickPolish.clean("음"))
        assertEquals("", QuickPolish.clean(""))
    }

    @Test fun `bridge polish submits, polls and parses utterances`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"p1","status":"queued"}"""))
        server.enqueue(MockResponse().setBody("""{"job_id":"p1","status":"done","provider_used":"agy","result":{"utterances":[{"u":3,"text":"정리됨"}]}}"""))
        val c = BridgeClient(OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build(), server.url("/").toString(), "t", initialPollMs = 5, maxPollMs = 10)
        val out = c.polish(PolishRequest("k1", listOf(PolishUtteranceWire(3, "어 정리 안 됨")), fallbackOrder = listOf("agy")))
        assertEquals(listOf(PolishUtteranceWire(3, "정리됨")), out)
        val post = server.takeRequest()
        assertEquals("/v1/polish", post.path)
        assertEquals("k1", post.getHeader("Idempotency-Key"))
        val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
        assertEquals("k1", body["idempotency_key"]!!.jsonPrimitive.content)
        assertEquals(3, body["utterances"]!!.jsonArray[0].jsonObject["u"]!!.jsonPrimitive.content.toInt())
        assertNull(body["glossary"]) // omitted when empty
        assertEquals("/v1/polish/p1", server.takeRequest().path)
    }

    @Test fun `old bridge without polish is reported as unsupported`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("404 page not found"))
        val c = BridgeClient(OkHttpClient(), server.url("/").toString(), "t")
        try {
            c.polish(PolishRequest("k", listOf(PolishUtteranceWire(0, "a"))))
            fail()
        } catch (e: BridgeException.Unsupported) {
            assertNotNull(e)
        }
    }

    @Test
    fun doneMessageTellsWhatWasNotMade() {
        fun msg(total: Int, rejected: Int, skipped: Int) =
            PolishRules.doneMessage(io.github.stopthinkingman.kirok.data.polish.PolishProgress(total, total, rejected, skipped))
        assertEquals("정리본을 만들었습니다", msg(2, 0, 0))
        assertEquals("정리본을 만들었습니다 · 1개 묶음은 검증에 실패해 원문으로 둡니다 · 너무 긴 발화 3개는 보내지 못했습니다", msg(2, 1, 3))
        assertEquals("정리본을 만들지 못했습니다 · 2개 묶음은 검증에 실패해 원문으로 둡니다", msg(2, 2, 0))
        assertEquals("정리본을 만들지 못했습니다 · 너무 긴 발화 1개는 보내지 못했습니다", msg(0, 0, 1))
        assertEquals("새로 정리할 발화가 없습니다", msg(0, 0, 0))
        val list = listOf(u(0, "가".repeat(12_001)), u(1, "가".repeat(12_000)), u(2, " "))
        assertEquals(1, PolishRules.skippedLong(list, emptyList()))
        assertEquals(listOf(1), PolishRules.batches(list, emptyList()).flatten().map { it.u })
    }
}
