package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.guess.GuessRules.Guess
import io.github.stopthinkingman.kirok.data.guess.GuessRules.Span
import io.github.stopthinkingman.kirok.data.polish.PolishRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2 추측 보정 rules. Every sentence here is made up. */
class GuessRulesTest {
    @Test fun hashIsThePolishHash() {
        for (s in listOf("", "벨로나 출시 일정", "Mixed 텍스트 123")) assertEquals(PolishRules.sourceHash(s), GuessRules.hash(s))
        assertEquals(16, GuessRules.hash("가").length)
    }

    @Test fun locateCountsCaseSensitiveOccurrencesFromZero() {
        val t = "벨로나 그리고 벨로나, 또 벨로나"
        assertEquals(Span(0, 3), GuessRules.locate(t, "벨로나", 0))
        assertEquals(Span(8, 11), GuessRules.locate(t, "벨로나", 1))
        assertEquals(Span(15, 18), GuessRules.locate(t, "벨로나", 2))
        assertNull(GuessRules.locate(t, "벨로나", 3))
        assertNull(GuessRules.locate(t, "벨로나", -1))
        assertNull(GuessRules.locate("Kirok kirok", "KIROK", 0))
        assertEquals(Span(6, 11), GuessRules.locate("Kirok kirok", "kirok", 0))
        assertEquals(2, GuessRules.occurrences("aaaa", "aa").size) // non-overlapping
    }

    @Test fun applyFromTheEndKeepsEarlierPositions() {
        val t = "벨로나 출시 벨로나 일정"
        val r = GuessRules.apply(t, listOf(Guess(1, "벨로나", "벨로라 프로", 0), Guess(2, "벨로나", "벨로라", 1)))
        assertEquals("벨로라 프로 출시 벨로라 일정", r.text)
        assertEquals(setOf(1L, 2L), r.appliedIds.toSet())
        assertTrue(r.skippedIds.isEmpty())
    }

    @Test fun overlappingGuessesKeepTheOneStartingFirst() {
        val t = "노을빛소리 팀"
        val r = GuessRules.apply(t, listOf(Guess(1, "빛소리", "빛 소리", 0), Guess(2, "노을빛", "노을 빛", 0)))
        assertEquals("노을 빛소리 팀", r.text)
        assertEquals(listOf(2L), r.appliedIds)
        assertEquals(listOf(1L), r.skippedIds)
        // A guess whose occurrence is gone is skipped, never applied elsewhere.
        val gone = GuessRules.apply(t, listOf(Guess(3, "없는말", "있는말", 0), Guess(4, "팀", "모임", 1)))
        assertEquals(t, gone.text)
        assertEquals(listOf(3L, 4L), gone.skippedIds)
    }

    @Test fun glossarySkipsPlacesThatAlreadyReadAsTheTerm() {
        val terms = listOf("노을빛소리" to listOf("빛소리"))
        val g = GuessRules.fromGlossary("노을빛소리 팀과 빛소리 회의", terms)
        assertEquals(listOf(Guess(0, "빛소리", "노을빛소리", 1)), g)
        assertTrue(GuessRules.fromGlossary("노을빛소리 팀", terms).isEmpty())
    }

    @Test fun glossaryPrefersTheLongerFromAndKeepsTheTextAsWritten() {
        val terms = listOf(
            "벨로라" to listOf("벨로"),
            "벨로라 프로" to listOf("벨로나 프로"),
        )
        val g = GuessRules.fromGlossary("새 벨로나 프로 모델", terms)
        assertEquals(listOf(Guess(0, "벨로나 프로", "벨로라 프로", 0)), g)
        // case-insensitive match, stored as written
        val c = GuessRules.fromGlossary("the KIRAK app and kirak", listOf("Kirok" to listOf("kirak")))
        assertEquals(listOf(Guess(0, "KIRAK", "Kirok", 0), Guess(0, "kirak", "Kirok", 0)), c)
    }

    @Test fun glossarySkipsShortMisheardAndCapsAt20() {
        assertTrue(GuessRules.fromGlossary("가 나 다", listOf("가나다" to listOf("가"))).isEmpty())
        val text = (1..30).joinToString(" ") { "벨로나" }
        val g = GuessRules.fromGlossary(text, listOf("벨로라" to listOf("벨로나")))
        assertEquals(GuessRules.MAX_PER_UTTERANCE, g.size)
        assertEquals((0 until 20).toList(), g.map { it.nth })
    }

    @Test fun labelsAlwaysSayGuess() {
        assertTrue(GuessRules.notice(setOf("glossary")).startsWith("용어집을 기준으로 추측한 보정입니다."))
        for (s in listOf(emptySet(), setOf("glossary"), setOf("ai"), setOf("ai", "glossary"))) assertTrue(GuessRules.notice(s).contains("추측"))
        assertTrue(GuessRules.sourceLabel("glossary").contains("추측"))
        assertEquals("· 용어집 보정(수락)", GuessRules.editTag("glossary"))
        assertEquals("· AI 보정(수락)", GuessRules.editTag("ai"))
        assertEquals("· 수정됨", GuessRules.editTag("user"))
        assertEquals("· 수정됨", GuessRules.editTag(null))
        assertEquals("ai", GuessRules.originOf(listOf("glossary", "ai")))
        assertEquals("glossary", GuessRules.originOf(listOf("glossary")))
    }
}
