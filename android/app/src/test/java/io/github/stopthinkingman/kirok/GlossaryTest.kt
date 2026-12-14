package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** §6.6 glossary (2-1): migration, bulk paste, bridge selection, find & replace suggestions. */
class GlossaryTest {
    private fun term(id: Long, t: String, mis: String? = null, pinned: Boolean = false, created: Long = id) =
        GlossaryTermEntity(id = id, term = t, misheard = mis, pinned = pinned, createdAtMs = created)

    @Test fun `v2 vocabulary moves entirely, even past 500, deduplicated and trimmed`() {
        val words = (1..620).map { "용어$it" } + listOf(" 용어1 ", "", "  ")
        val rows = GlossaryRules.fromVocabulary(words, now = 1000)
        assertEquals(620, rows.size)
        assertEquals("용어1", rows.first().term)
        assertTrue(rows.zipWithNext().all { (a, b) -> a.createdAtMs < b.createdAtMs }) // original order kept
    }

    @Test fun `room never cuts existing terms, only blocks adding`() {
        assertEquals(0, GlossaryRules.room(existing = 1020, incoming = 5))
        assertEquals(3, GlossaryRules.room(existing = 997, incoming = 10))
        assertEquals(2, GlossaryRules.room(existing = 0, incoming = 2))
    }

    @Test fun `bulk paste parses plain, pipe and equals forms`() {
        val rows = GlossaryRules.parseLines(
            """
            # 주석
            갤럭시
            클로드 | 클라우드, 크로드 | AI 모델
            탈레스케일 = 테일스케일
            갤럭시
            """.trimIndent(),
        )
        assertEquals(listOf("갤럭시", "클로드", "탈레스케일"), rows.map { it.term })
        assertEquals(listOf("클라우드", "크로드"), GlossaryRules.misheard(rows[1]))
        assertEquals("AI 모델", rows[1].note)
        assertEquals(listOf("테일스케일"), GlossaryRules.misheard(rows[2]))
    }

    @Test fun `export round-trips through parse`() {
        val src = listOf(term(1, "클로드", "클라우드\n크로드").copy(note = "AI"), term(2, "갤럭시"), term(3, "브리지", "브릿지"))
        val back = GlossaryRules.parseLines(GlossaryRules.exportText(src))
        assertEquals(src.map { it.term }, back.map { it.term })
        assertEquals(src.map { GlossaryRules.misheard(it) }, back.map { GlossaryRules.misheard(it) })
        assertEquals("AI", back[0].note)
    }

    @Test fun `clean caps lengths, drops self mishearing and blank terms`() {
        assertNull(GlossaryRules.clean("  ", emptyList(), null, false))
        val e = GlossaryRules.clean("가".repeat(80), listOf("가".repeat(80), "나", "나", "다", "라", "마", "바", "사"), "설".repeat(90), true)!!
        assertEquals(60, e.term.length)
        assertEquals(60, e.note!!.length)
        assertEquals(5, GlossaryRules.misheard(e).size)
    }

    @Test fun `bridge glossary - pinned first, then terms occurring in the transcript, deterministic, max 200`() {
        val terms = listOf(
            term(1, "주간회의", pinned = false),
            term(2, "클로드", "클라우드"),
            term(3, "고정용어", pinned = true),
            term(4, "안나오는말"),
        )
        val out = GlossaryRules.forBridge(terms, "오늘 클라우드로 정리한 주간회의 내용")
        assertEquals(listOf("고정용어", "주간회의", "클로드"), out.map { it.term })
        assertEquals(listOf("클라우드"), out[2].misheard)
        // Same input in another order → same output (part of the idempotency key).
        assertEquals(out, GlossaryRules.forBridge(terms.reversed(), "오늘 클라우드로 정리한 주간회의 내용"))
        val many = (1..300).map { term(it.toLong(), "t$it", pinned = true) }
        assertEquals(200, GlossaryRules.forBridge(many, "").size)
    }

    @Test fun `suggestions count mishearings, most frequent first, nothing for absent ones`() {
        val terms = listOf(term(1, "클로드", "클라우드"), term(2, "브리지", "브릿지\n없는표기"))
        val s = GlossaryRules.suggestions(terms, listOf("브릿지 켜고 브릿지 확인", "클라우드 요약"))
        assertEquals(listOf("브릿지" to 2, "클라우드" to 1), s.map { it.misheard to it.count })
        assertEquals("브리지", s[0].term)
    }

    @Test fun `gemini vocabulary puts pinned terms first`() {
        val v = GlossaryRules.vocabulary(listOf(term(1, "a", created = 1), term(2, "b", pinned = true, created = 2), term(3, "c", created = 3)))
        assertEquals(listOf("b", "a", "c"), v)
    }
}
