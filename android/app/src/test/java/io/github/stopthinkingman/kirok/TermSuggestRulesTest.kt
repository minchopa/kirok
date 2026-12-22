package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules.Pair2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2 단어 등록 추천 rules. Every sentence here is made up. */
class TermSuggestRulesTest {
    @Test fun oneWordReplaced() {
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.pairsFromEdit("벨로나 출시 일정은 다음 주", "벨로라 출시 일정은 다음 주"))
        // a shared trailing particle and punctuation are not part of the pair
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.pairsFromEdit("이번 벨로나가 좋아요.", "이번 벨로라가 좋아요."))
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.pairsFromEdit("모델은 벨로나.", "모델은 벨로라."))
        // a one-word utterance
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.pairsFromEdit("벨로나", "벨로라"))
    }

    @Test fun threeSpansYesFourNo() {
        val three = TermSuggestRules.pairsFromEdit("가나다 하나 라마바 둘 사아자 셋", "가나닭 하나 라마밤 둘 사아잘 셋")
        assertEquals(listOf(Pair2("가나다", "가나닭"), Pair2("라마바", "라마밤"), Pair2("사아자", "사아잘")), three)
        assertTrue(TermSuggestRules.pairsFromEdit("가나다 하나 라마바 둘 사아자 셋 차카타", "가나닭 하나 라마밤 둘 사아잘 셋 차카탁").isEmpty())
    }

    @Test fun wholeSentenceOrInsertOnlyGivesNothing() {
        assertTrue(TermSuggestRules.pairsFromEdit("오늘 회의는 짧게 끝났습니다", "내일 다시 모여서 정리하기로 했어요").isEmpty())
        assertTrue("short sentence, nothing in common", TermSuggestRules.pairsFromEdit("좋아요 그렇게 해요", "아니요 다음에 봐요").isEmpty())
        assertTrue(TermSuggestRules.pairsFromEdit("견적서 보내 주세요", "견적서 꼭 보내 주세요").isEmpty())
        assertTrue(TermSuggestRules.pairsFromEdit("견적서 꼭 보내 주세요", "견적서 보내 주세요").isEmpty())
        assertTrue(TermSuggestRules.pairsFromEdit("같은 문장", "같은 문장").isEmpty())
        // a span over 20 chars is not a word
        assertTrue(TermSuggestRules.pairsFromEdit("앞 가나다 뒤", "앞 가나다라마바사아자차카타파하가나다라마바사 뒤").isEmpty())
    }

    @Test fun editingTheSameUtteranceAgainDoesNotCountTheSamePairTwice() {
        val original = "벨로나 출시 일정은 다음 주"
        val first = "벨로라 출시 일정은 다음 주"
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.newPairs(original, original, first))
        // a typo fix later in the same utterance: 벨로나→벨로라 is already there
        val second = "벨로라 출시 일정은 다음 주에"
        assertTrue(TermSuggestRules.newPairs(original, first, second).none { it == Pair2("벨로나", "벨로라") })
        assertTrue(TermSuggestRules.newPairs(original, first, first).isEmpty())
    }

    @Test fun replaceGivesOnePair() {
        assertEquals(Pair2("벨로나", "벨로라"), TermSuggestRules.pairFromReplace(" 벨로나 ", "벨로라"))
        assertNull(TermSuggestRules.pairFromReplace("벨로나", " "))
        assertNull(TermSuggestRules.pairFromReplace("", "벨로라"))
    }

    @Test fun acceptableFilters() {
        assertTrue(TermSuggestRules.acceptable(Pair2("벨로나", "벨로라")))
        assertFalse("same", TermSuggestRules.acceptable(Pair2("벨로라", "벨로라")))
        assertFalse("too short", TermSuggestRules.acceptable(Pair2("가", "가나")))
        assertFalse("too long", TermSuggestRules.acceptable(Pair2("가".repeat(61), "가나")))
        assertFalse("spaces only", TermSuggestRules.acceptable(Pair2("벨로 라", "벨로라")))
        assertFalse("punctuation only", TermSuggestRules.acceptable(Pair2("벨로라!", "벨로라")))
        assertFalse("case only", TermSuggestRules.acceptable(Pair2("kirok", "Kirok")))
        assertFalse("particle only", TermSuggestRules.acceptable(Pair2("벨로라가", "벨로라는")))
        assertFalse("particle only", TermSuggestRules.acceptable(Pair2("벨로라", "벨로라를")))
        assertFalse("numbers only", TermSuggestRules.acceptable(Pair2("3,000", "삼천")))
        assertFalse("symbols only", TermSuggestRules.acceptable(Pair2("##", "벨로라")))
        assertFalse("different numbers", TermSuggestRules.acceptable(Pair2("3시 회의", "4시 회의")))
        assertTrue(TermSuggestRules.acceptable(Pair2("A3 모델", "에이3 모델")))
    }

    @Test fun edgePunctuationIsCutAndInnerSymbolsStay() {
        // M2.1 G: edge punctuation and symbols come off both sides; symbols inside stay.
        assertEquals("거야", TermSuggestRules.trimEdges("거야."))
        assertEquals("벨로라", TermSuggestRules.trimEdges("\"(벨로라)\","))
        assertEquals("A-1", TermSuggestRules.trimEdges("A-1."))
        assertEquals("K.TEST", TermSuggestRules.trimEdges("_K.TEST_"))
        assertEquals(listOf(Pair2("엑스레이", "X-RAY")), TermSuggestRules.pairsFromEdit("사진은 엑스레이.", "사진은 X-RAY."))
        assertEquals(listOf(Pair2("케이테스트", "K.TEST")), TermSuggestRules.pairsFromEdit("이건 케이테스트, 맞죠", "이건 K.TEST, 맞죠"))
        assertEquals(listOf(Pair2("벨로나", "벨로라")), TermSuggestRules.pairsFromEdit("그건 '벨로나' 정말", "그건 \"벨로라\" 정말"))
        // The device report: "거야." → "거야._KTEST" is text added after the word, not a misheard word.
        assertTrue(TermSuggestRules.pairsFromEdit("그렇게 하는 거야.", "그렇게 하는 거야._KTEST").isEmpty())
        assertFalse(TermSuggestRules.acceptable(Pair2("거야", "거야._KTEST")))
        assertFalse(TermSuggestRules.acceptable(Pair2("회의", "메모/회의")))
        // After cutting, a pair that is no longer acceptable is dropped (only punctuation differed).
        assertTrue(TermSuggestRules.pairsFromEdit("좋아요 벨로라.", "좋아요 벨로라!").isEmpty())
        assertEquals(Pair2("벨로나", "벨로라"), TermSuggestRules.pairFromReplace("벨로나,", "(벨로라)"))
        assertNull(TermSuggestRules.pairFromReplace("벨로라.", "벨로라!"))
    }

    @Test fun visibleRule() {
        assertFalse(TermSuggestRules.visible("edit", 1))
        assertTrue(TermSuggestRules.visible("edit", 2))
        assertTrue(TermSuggestRules.visible("replace", 1))
        assertTrue(TermSuggestRules.visible("ai", 1))
    }

    @Test fun promptPicksTheParticle() {
        assertEquals("'벨로나' → '벨로라'를 용어집에 등록할까요?", TermSuggestRules.prompt("벨로나", "벨로라"))
        assertEquals("'빛소리' → '노을빛소림'을 용어집에 등록할까요?", TermSuggestRules.prompt("빛소리", "노을빛소림"))
        assertEquals("'kirak' → 'Kirok'을(를) 용어집에 등록할까요?", TermSuggestRules.prompt("kirak", "Kirok"))
        assertTrue(TermSuggestRules.NOTICE.contains("'추측 보정'"))
    }
}
