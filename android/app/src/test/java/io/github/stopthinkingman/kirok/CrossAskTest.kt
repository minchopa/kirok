package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.ask.CrossAsk
import io.github.stopthinkingman.kirok.data.ask.CrossDoc
import io.github.stopthinkingman.kirok.data.ask.CrossScope
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.network.bridge.AskCitation
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.AskSourceWire
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** §6.7 / §9.8 multi-recording Ask (2-3): narrowing, the deleted/excluded invariant, citation checks, wire shape. */
class CrossAskTest {
    private fun rec(id: Long, title: String, deleted: Boolean = false, excluded: Boolean = false, transcribed: Boolean = true, at: Long = id * 1000, collection: Long? = null, tags: String? = null) =
        RecordingEntity(
            id = id, mediaUri = "content://m/$id", displayName = "r$id.m4a", source = RecordingSource.VOICE, sizeBytes = 1, durationMs = 600_000,
            dateAddedSec = at / 1000, state = RecordingState.DONE, title = title, recordedAtMs = at,
            transcriptText = if (transcribed) "본문 $title" else null, summaryText = "요약 $title", summaryFirstLine = "첫줄 $title",
            deletedAtMs = if (deleted) 1L else null, askExcluded = excluded, collectionId = collection, tags = tags,
        )

    private fun utt(n: Int, text: String, speaker: String? = "1") =
        EffectiveUtterance(n, speaker, speaker, n * 10_000L, n * 10_000L + 9_000, n * 2, n * 2 + 2, text, text, false, false)

    private fun doc(r: RecordingEntity, vararg texts: String) = CrossDoc(r, texts.mapIndexed { i, t -> utt(i, t) }, emptyMap(), r.summaryText)

    @Test fun `tokens strip particles and endings and drop interrogatives`() {
        assertEquals(listOf("지난달", "a사", "합의한", "납기"), CrossAsk.tokens("지난달 A사와 합의한 납기가 언제였지?"))
        assertEquals("\"지난달*\" OR \"a사*\" OR \"합의한*\" OR \"납기*\"", CrossAsk.ftsAny("지난달 A사와 합의한 납기가 언제였지?"))
        assertNull(CrossAsk.ftsAny("언제? 뭐야!"))
    }

    @Test fun `deleted, excluded and untranscribed recordings never reach the request even when FTS returns them`() {
        val docs = listOf(
            doc(rec(1, "A사 주간회의"), "납기는 1월 15일까지", "다른 이야기"),
            doc(rec(2, "삭제된 A사", deleted = true), "납기 비밀"),
            doc(rec(3, "제외된 A사", excluded = true), "납기 민감"),
            doc(rec(4, "전사 전", transcribed = false), "납기"),
            doc(rec(5, "김팀장 통화"), "20일로 미루는 걸로 납기 조정"),
        )
        val plan = CrossAsk.plan("A사 납기가 언제였지", docs, hits = listOf(2, 3, 4, 1, 5, 99))
        val ids = plan.sources.map { it.recordingId }
        assertTrue(ids.containsAll(listOf(1L, 5L)))
        assertFalse(ids.any { it in setOf(2L, 3L, 4L, 99L) })
        val text = plan.wire.joinToString { it.title + it.summary + it.excerpt }
        assertFalse(text.contains("비밀") || text.contains("민감") || text.contains("삭제된") || text.contains("제외된"))
        // refs are temporary r1.. (never DB ids), unique
        assertEquals(plan.sources.indices.map { "r${it + 1}" }, plan.sources.map { it.ref })
        assertEquals(listOf(1L, 5L), plan.recordedIds.sorted())
    }

    @Test fun `scope limits the pool and the out-of-scope hits are ignored`() {
        val now = 100L * 86_400_000L
        val docs = listOf(
            doc(rec(1, "A", collection = 7, tags = "견적", at = now - 1000), "납기 A"),
            doc(rec(2, "B", collection = 8, at = now - 40L * 86_400_000L), "납기 B"),
        )
        fun inScope(s: CrossScope) = docs.filter { s.matches(it.rec, now) }
        assertEquals(listOf(1L), CrossAsk.plan("납기", inScope(CrossScope(CrossScope.COLLECTION, collectionId = 7)), listOf(1, 2)).sources.map { it.recordingId })
        assertEquals(listOf(1L), CrossAsk.plan("납기", inScope(CrossScope(CrossScope.TAG, tag = "견적")), listOf(1, 2)).sources.map { it.recordingId })
        assertEquals(listOf(1L), CrossAsk.plan("납기", inScope(CrossScope(CrossScope.RECENT, days = 30)), listOf(1, 2)).sources.map { it.recordingId })
        assertEquals(listOf(2L), CrossAsk.plan("납기", inScope(CrossScope(CrossScope.SELECTED, ids = listOf(2))), listOf(1, 2)).sources.map { it.recordingId })
    }

    @Test fun `excerpt keeps two utterances of context with stable numbers and the 1500 char cap`() {
        val d = doc(rec(1, "회의"), "인사", "날씨", "잡담", "납기는 1월 15일", "확인", "정리", "끝인사", "기타")
        val (ex, us) = CrossAsk.excerpt(d, listOf("납기"))
        assertEquals(setOf(1, 2, 3, 4, 5), us)
        assertTrue(ex.startsWith("[u1 00:10]"))
        assertTrue(ex.contains("[u3 00:30] 화자 1: 납기는 1월 15일"))
        val big = doc(rec(2, "긴"), *Array(200) { "납기 " + "가".repeat(100) })
        assertTrue(CrossAsk.excerpt(big, listOf("납기")).first.length <= CrossAsk.EXCERPT_CHARS)
    }

    @Test fun `top 8 with excerpts, then up to 30 others with first line only, no match falls back to recent summaries`() {
        val docs = (1L..50L).map { doc(rec(it, "회의$it"), if (it <= 10) "납기 이야기" else "다른 이야기") }
        val plan = CrossAsk.plan("납기", docs, hits = (1L..10L).toList())
        assertEquals(8 + 30, plan.sources.size)
        assertTrue(plan.sources.take(8).all { it.wire.excerpt.isNotEmpty() && it.recorded })
        assertTrue(plan.sources.drop(8).all { it.wire.excerpt.isEmpty() && !it.recorded && it.wire.summary.startsWith("첫줄") })
        val none = CrossAsk.plan("우주선", docs, hits = emptyList())
        assertEquals((50L downTo 43L).toList(), none.sources.take(8).map { it.recordingId })
        assertTrue(none.sources.take(8).all { it.wire.excerpt.isEmpty() && it.wire.summary.startsWith("요약") })
        assertTrue(plan.totalChars <= CrossAsk.TOTAL_CHARS)
    }

    @Test fun `citations - unknown ref dropped, u outside the excerpt loses its time, deleted at response dropped`() {
        val d1 = doc(rec(1, "A사 주간회의"), "인사", "날씨", "잡담", "잡담2", "잡담3", "잡담4", "납기는 1월 15일까지는 맞춥니다")
        val d2 = doc(rec(2, "김팀장"), "20일로 미루는 걸로 납기 조정")
        val plan = CrossAsk.plan("납기", listOf(d1, d2), listOf(1, 2))
        val r1 = plan.sources.first { it.recordingId == 1L }.ref
        val r2 = plan.sources.first { it.recordingId == 2L }.ref
        val by = mapOf(1L to d1.utterances, 2L to d2.utterances)
        val out = CrossAsk.validate(
            listOf(
                AskCitation("01:00", "1월 15일까지는", r1, 6),
                AskCitation("00:00", "인사", r1, 0), // u0 was not in the excerpt → no time
                AskCitation("00:00", "아무 말", "r99", 0), // not sent
                AskCitation("00:00", "20일로 미루는", r2, 0),
            ),
            plan, { by[it].orEmpty() }, alive = { it != 2L },
        )
        assertEquals(2, out.size)
        assertEquals(60_000L, out[0].ms)
        assertEquals(6, out[0].u)
        assertEquals("01:00", out[0].label)
        assertNull(out[1].ms)
        assertNull(out[1].u)
        // quote far from the utterance → no jump
        val far = CrossAsk.validate(listOf(AskCitation("01:00", "전혀 다른 문장입니다", r1, 6)), plan, { by[it].orEmpty() }, { true })
        assertNull(far.single().ms)
        assertFalse(CrossAsk.stillAllowed(plan) { it != 2L })
        assertTrue(CrossAsk.stillAllowed(plan) { true })
    }

    @Test fun `single-recording Ask body is unchanged, multi body carries sources and an empty transcript`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setBody("""{"answer":"a","citations":[{"ref":"r1","u":41,"t":"14:20","quote":"q"}]}"""))
            server.enqueue(MockResponse().setBody("""{"answer":"b","citations":[]}"""))
            val c = BridgeClient(OkHttpClient(), server.url("/").toString(), "t")
            val multi = c.ask(AskRequest(question = "q", transcript = "", sources = listOf(AskSourceWire("r1", "A", "2026-12-03T05:00:00Z", "s", "[u41 14:20] x"))))
            assertEquals("r1", multi.citations.single().ref)
            assertEquals(41, multi.citations.single().u)
            val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertEquals("r1", body["sources"]!!.jsonArray[0].jsonObject["ref"]!!.jsonPrimitive.content)
            assertEquals("[u41 14:20] x", body["sources"]!!.jsonArray[0].jsonObject["excerpt"]!!.jsonPrimitive.content)
            c.ask(AskRequest(question = "q", transcript = "t"))
            val single = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            assertFalse("sources" in single)
            assertFalse("glossary" in single)
        } finally {
            server.shutdown()
        }
    }
}
