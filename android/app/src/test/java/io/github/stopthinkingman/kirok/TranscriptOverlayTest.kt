package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** §6.4 overlay corrections + §6.5 numbered utterances. */
class TranscriptOverlayTest {
    private fun w(t: String, s: Long, sp: String?) = TranscriptWord(t, s, s + 500, sp)
    private val t = Transcript(
        "안녕하세요 반갑습니다 네 그럼 시작 하죠 다음",
        listOf(
            w("안녕하세요", 0, "1"), w("반갑습니다", 600, "1"),
            w("네", 1200, "2"),
            w("그럼", 1800, "1"), w("시작", 2400, "1"), w("하죠", 3000, "1"),
            w("다음", 10_000, "1"), // > 4 s gap → new utterance, same speaker
        ),
        diarized = true,
    )

    @Test fun utteranceSplitRuleIsFrozen() {
        // Utterance numbers / wordStart are stored keys (edits, evidence): the 4 s split rule must not change.
        val u = t.utterances()
        assertEquals(listOf(0, 2, 3, 6), u.map { it.wordStart })
        assertEquals(listOf("1", "2", "1", "1"), u.map { it.speaker })
        assertEquals(4, Transcript.groupUtterances(t.words).size)
        assertEquals(3, Transcript.groupUtterances(t.words, maxGapMs = 10_000).size) // the default is what we freeze
    }

    @Test fun editsOverlayWithoutTouchingOriginal() {
        val edits = listOf(TranscriptEditEntity(1, 3, text = "그럼 회의를 시작하죠"), TranscriptEditEntity(1, 2, speaker = "3"))
        val eff = EffectiveTranscript.build(t, edits)
        assertEquals("그럼 회의를 시작하죠", eff[2].text)
        assertEquals("그럼 시작 하죠", eff[2].originalText)
        assertTrue(eff[2].textEdited)
        assertEquals("3", eff[1].speaker)
        assertTrue(eff[1].speakerEdited && !eff[1].textEdited)
        assertFalse(eff[0].edited)
        assertEquals(listOf(0, 1, 2, 3), eff.map { it.n })
        // blank edit = no edit (never empties the transcript)
        assertEquals("네", EffectiveTranscript.build(t, listOf(TranscriptEditEntity(1, 2, text = "  "))).let { it[1].text })
    }

    @Test fun formats() {
        val eff = EffectiveTranscript.build(t, listOf(TranscriptEditEntity(1, 0, text = "안녕")))
        val v2 = EffectiveTranscript.format(eff, mapOf("1" to "김팀장"))
        assertTrue(v2.startsWith("[00:00] 김팀장: 안녕\n[00:01] 화자 2: 네"))
        val numbered = EffectiveTranscript.format(eff, emptyMap(), numbered = true)
        assertTrue(numbered.lines()[3].startsWith("[u3 00:10] 화자 1: 다음"))
        assertEquals("안녕\n네\n그럼 시작 하죠\n다음", EffectiveTranscript.plainText(eff))
    }

    @Test fun findReplaceAndSpeakerRuns() {
        val eff = EffectiveTranscript.build(t, emptyList())
        val hits = EffectiveTranscript.replaceAll(eff, "시작", "개시")
        assertEquals(1, hits.size)
        assertEquals("그럼 개시 하죠", hits.single().second)
        assertEquals(0, EffectiveTranscript.replaceAll(eff, "", "x").size)
        assertEquals(1, EffectiveTranscript.count(eff, "네"))
        // run from utterance 2 = utterances 2..3 (same original speaker until the next change)
        assertEquals(listOf(2, 3), EffectiveTranscript.speakerRun(eff, 2).map { it.n })
        assertEquals(listOf(0), EffectiveTranscript.speakerRun(eff, 0).map { it.n })
    }

    @Test fun exportTranscriptCarriesCorrections() {
        assertSame(t, EffectiveTranscript.toTranscript(t, EffectiveTranscript.build(t, emptyList())))
        val eff = EffectiveTranscript.build(t, listOf(TranscriptEditEntity(1, 3, text = "고친 문장")))
        val out = EffectiveTranscript.toTranscript(t, eff)
        assertEquals(listOf("안녕하세요 반갑습니다", "네", "고친 문장", "다음"), out.utterances().map { it.text })
    }

    @Test fun plainTranscriptWithoutWords() {
        val plain = Transcript("통째 본문")
        val eff = EffectiveTranscript.build(plain, listOf(TranscriptEditEntity(1, EffectiveTranscript.WHOLE, text = "고친 본문")))
        assertEquals("고친 본문", EffectiveTranscript.format(eff, emptyMap(), numbered = true))
    }
}
