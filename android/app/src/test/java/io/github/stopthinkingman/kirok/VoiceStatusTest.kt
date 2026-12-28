package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.detail.SpeakerDraft
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan
import io.github.stopthinkingman.kirok.voice.VoiceStatus
import io.github.stopthinkingman.kirok.voice.VoiceStatus.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.15.2: a name that shows in the sheet but whose voice was never stored. */
class VoiceStatusTest {
    private val guess = Facts(enabled = true, modelReady = true, plan = Plan.EXTRACT, name = "가람", origin = "ai")
    private val own = guess.copy(origin = "user")
    private fun line(f: Facts, typed: String = f.name, registered: Set<String> = emptySet()) = VoiceStatus.line(f, typed, registered)
    /** What 저장 saves: [stored] is what the sheet shows, [f] what is true by then. */
    private fun saved(f: Facts, draft: SpeakerDraft = SpeakerDraft("k"), stored: Map<String, String> = mapOf("A" to f.name)) =
        VoiceStatus.keep(mapOf("A" to f), emptySet(), draft.untouched(stored)) + draft.toSave()

    @Test fun aGuessLeftAsItIsIsSavedAndLearned() {
        assertEquals(VoiceStatus.Line("목소리 미등록 · AI가 추정한 이름이에요", canTry = true), line(guess))
        assertEquals(mapOf("A" to "가람"), saved(guess))
        assertEquals("a stored voice will do", mapOf("A" to "가람"), saved(guess.copy(plan = Plan.USE_STORED)))
    }

    @Test fun whatTheUserTypedGoesBeforeTheGuess() {
        val stored = mapOf("A" to "가람")
        assertEquals(mapOf("A" to "나래"), saved(guess, SpeakerDraft("k").type("A", "나래", stored)))
        assertEquals("cleared", mapOf("A" to ""), saved(guess, SpeakerDraft("k").type("A", "", stored)))
        assertEquals("typed and undone", mapOf("A" to "가람"), saved(guess, SpeakerDraft("k").type("A", "나래", stored).undo("A")))
    }

    @Test fun theSameNameIsTriedAgainAfterAFailure() {
        for (failed in listOf(Plan.EXTRACT, Plan.USE_STORED, Plan.SKIP_UNRELIABLE, null)) {
            assertEquals("$failed", mapOf("A" to "가람"), saved(own.copy(failed = failed)))
            assertTrue("$failed", line(own.copy(failed = failed)).canTry)
        }
        assertEquals("confirmed with its button, which failed", mapOf("A" to "가람"), saved(own.copy(failed = Plan.EXTRACT), SpeakerDraft("k").handle("A")))
        assertEquals("목소리 미등록 · 기억하지 못했어요. 다시 시도해 주세요", line(own.copy(failed = Plan.EXTRACT)).text)
        assertEquals("목소리 미등록 · 여러 사람 목소리가 섞였을 수 있어요", line(own.copy(failed = Plan.SKIP_UNRELIABLE)).text)
    }

    /** A was corrected to B with "목소리 기억하기", and 저장 came before the sheet knew. */
    @Test fun aNameThatWasJustCorrectedDoesNotComeBack() {
        val sheet = mapOf("A" to "가람") // still the old name
        val draft = SpeakerDraft("k").type("A", "나래", sheet).handle("A")
        for (now in listOf(own.copy(name = "나래"), own.copy(name = "나래", working = true), own.copy(name = "나래", linked = true), own.copy(name = "나래", failed = Plan.EXTRACT)))
            assertEquals("$now", emptyMap<String, String>(), saved(now, draft, sheet))
        assertEquals("the sheet knows, and it failed: again", mapOf("A" to "나래"), saved(own.copy(name = "나래", failed = Plan.EXTRACT), draft, mapOf("A" to "나래")))
    }

    @Test fun aSpaceAtTheEndIsNoOtherName() {
        assertEquals(mapOf("A" to "가람"), saved(own.copy(failed = Plan.EXTRACT), SpeakerDraft("k").type("A", "가람 ", mapOf("A" to "가람"))))
    }

    @Test fun nothingIsSavedAgainWhereItCannotHelp() {
        val not = mapOf(
            "registered" to own.copy(linked = true), "at it" to own.copy(working = true), "off" to own.copy(enabled = false),
            "waits for the model" to own.copy(modelReady = false, waiting = true), "too short" to own.copy(plan = Plan.SKIP_TOO_SHORT),
            "no audio" to own.copy(plan = Plan.SKIP_NO_AUDIO), "no name" to own.copy(name = "", origin = null), "a number" to own.copy(name = "화자 2"),
        )
        not.forEach { (why, f) -> assertEquals(why, emptyMap<String, String>(), saved(f)); assertFalse(why, line(f).canTry) }
        // The user deleted this voice: another name being saved must not bring it back. The button may.
        val deleted = own.copy(origin = "voice")
        assertEquals(emptyMap<String, String>(), saved(deleted))
        assertTrue(line(deleted).canTry)
    }

    @Test fun oneLineSaysWhereEachVoiceStands() {
        assertEquals("목소리 등록됨", line(own.copy(linked = true)).text)
        assertEquals("목소리를 기억하는 중", line(own.copy(working = true, linked = true)).text)
        assertEquals("목소리 미등록 · 음성 지문이 꺼져 있어요", line(guess.copy(enabled = false)).text)
        assertEquals("목소리 미등록 · 말소리가 5초보다 짧아요", line(guess.copy(plan = Plan.SKIP_TOO_SHORT)).text)
        assertEquals("목소리 미등록 · 원본 녹음이 없어요", line(guess.copy(plan = Plan.SKIP_NO_AUDIO)).text)
        assertEquals("목소리 미등록 · 이름을 붙이면 기억해요", line(own.copy(name = "", origin = null)).text)
        assertEquals("목소리 미등록 · 음성 모델이 없어요", line(own.copy(modelReady = false)).text)
        assertEquals("목소리 미등록 · 음성 모델을 받으면 기억해요", line(own.copy(modelReady = false, waiting = true)).text)
        assertEquals("another name than the registered one", VoiceStatus.Line("목소리 미등록 · 저장하면 기억해요", true), line(own.copy(linked = true), "나래"))
        assertEquals("등록된 사람 · 이 녹음의 목소리는 미등록", line(guess, registered = setOf("가람")).text)
    }
}
