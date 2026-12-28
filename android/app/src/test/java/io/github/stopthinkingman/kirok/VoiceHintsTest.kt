package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.voice.VoiceHint
import io.github.stopthinkingman.kirok.voice.VoiceHints
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.SpeakerState
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Utterance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hint in the header of a recording and the lines of the list of registered voices. */
class VoiceHintsTest {
    private fun s(id: String, alias: String = "", decision: String? = null) = SpeakerState(id, alias, null, decision, null)
    private val talk = listOf(Utterance("A", 0, 9_000), Utterance("B", 10_000, 20_000), Utterance("A", 21_000, 23_000))
    private val call = VoiceHints.Input(
        enabled = true, isCall = true, counterpart = "가람", speakers = listOf(s("A"), s("B")), guessed = emptySet(),
        labels = mapOf("A" to "화자 1", "B" to "화자 2"), utterances = talk, hasSelfProfile = false, hasAudio = true, closed = false,
    )
    private fun of(i: VoiceHints.Input, oneTap: VoiceLearnRules.Chip? = null) = VoiceHints.of(i, oneTap)
    private fun me(i: VoiceHints.Input) = of(i) as? VoiceHint.WhoIsMe

    @Test fun whichSideIsMeIsAskedOnlyWhereItHelps() {
        val h = me(call)!!
        assertEquals(listOf("화자 1", "화자 2"), h.sides.map { it.label })
        assertEquals("가람", h.counterpart)
        val not = mapOf(
            "off" to call.copy(enabled = false), "not a call" to call.copy(isCall = false), "my voice is known" to call.copy(hasSelfProfile = true),
            "no recording" to call.copy(hasAudio = false), "three" to call.copy(speakers = call.speakers + s("C")), "one" to call.copy(speakers = listOf(s("A"))),
            "named already" to call.copy(speakers = listOf(s("A", "나"), s("B"))), "closed" to call.copy(closed = true),
        )
        not.forEach { (why, i) -> assertNull(why, me(i)) }
        assertTrue("the AI's guess is no answer", me(call.copy(speakers = listOf(s("A", "나"), s("B")), guessed = setOf("A"))) != null)
    }

    @Test fun theOtherNameComesOnlyFromAContactOrTheUser() {
        val h = me(call)!!
        assertEquals("가람", VoiceHints.otherName(h, "A"))
        assertEquals("a number is no name", "", VoiceHints.otherName(me(call.copy(counterpart = "+82 10-0000-0000"))!!, "A"))
        assertEquals("", VoiceHints.otherName(me(call.copy(counterpart = null))!!, "A"))
        val named = me(call.copy(speakers = listOf(s("A"), s("B", "나래"))))!!
        assertEquals("what the user wrote", "나래", VoiceHints.otherName(named, "A"))
        assertEquals("the other way round", "가람", VoiceHints.otherName(named, "B"))
        assertEquals("a guess is not offered", "", VoiceHints.otherName(me(call.copy(counterpart = null, speakers = listOf(s("A"), s("B", "나래")), guessed = setOf("B")))!!, "A"))
    }

    @Test fun threeSecondsOfOnePersonAlone() {
        for ((sp, from, to) in listOf(Triple("A", 200L, 8_800L), Triple("B", 10_200L, 19_800L))) {
            val c = VoiceHints.clip(talk, sp)!!
            assertEquals(3_000, c.durationMs)
            assertTrue("$sp $c", c.startMs >= from && c.endMs <= to)
        }
        assertEquals("a short one whole", 1_600, VoiceHints.clip(listOf(Utterance("A", 0, 2_000)), "A")!!.durationMs)
        assertNull("both talk", VoiceHints.clip(listOf(Utterance("A", 0, 9_000), Utterance("B", 0, 9_000)), "A"))
    }

    @Test fun namesAreAskedForWithWhatIsTrue() {
        val meeting = call.copy(isCall = false, speakers = listOf(s("A"), s("B"), s("C", "다솜")))
        fun text(i: VoiceHints.Input) = (of(i) as? VoiceHint.NameThem)?.text
        assertEquals("화자 3명 · 이름을 붙이면 다음부터 자동 표시", text(meeting))
        assertEquals("off: no promise", "화자 3명 · 이름을 붙일 수 있어요", text(meeting.copy(enabled = false)))
        assertEquals("nothing to learn from", "화자 3명 · 이름을 붙일 수 있어요", text(meeting.copy(hasAudio = false)))
        assertEquals("a stored voice is enough", "화자 3명 · 이름을 붙이면 다음부터 자동 표시", text(meeting.copy(hasAudio = false, speakers = listOf(s("A", decision = "none"), s("B"), s("C", "다솜")))))
        assertEquals("too short to learn", "화자 1명 · 이름을 붙일 수 있어요", text(meeting.copy(speakers = listOf(s("A")), utterances = listOf(Utterance("A", 0, 3_000)))))
        val guessed = meeting.copy(speakers = listOf(s("A", "가람"), s("B", "나래")), guessed = setOf("B"))
        assertEquals("a guess is not stored yet", "화자 2명 · 이름을 확인하면 목소리를 기억해요", text(guessed))
        assertNull("it has a name, and nothing can be learned", text(guessed.copy(enabled = false)))
        assertEquals("화자 2명 · 이름을 붙이면 다음부터 자동 표시", text(guessed.copy(speakers = listOf(s("A"), s("B", "나래")))))
        assertNull("all named", text(meeting.copy(speakers = listOf(s("A", "가람"), s("B", "나래")))))
        assertNull("closed", text(meeting.copy(closed = true)))
        assertEquals("a default label is no name", "화자 1명 · 이름을 붙이면 다음부터 자동 표시", text(meeting.copy(speakers = listOf(s("A", "화자 1")))))
    }

    @Test fun oneHintAtATime() {
        val chip = VoiceLearnRules.Chip("B", "가람")
        assertTrue(of(call, chip) is VoiceHint.WhoIsMe)
        val known = call.copy(hasSelfProfile = true)
        assertEquals(VoiceHint.OneTap(chip), of(known, chip))
        assertEquals("stays as it was: no X", VoiceHint.OneTap(chip), of(known.copy(closed = true), chip))
        assertFalse(VoiceHint.OneTap(chip).closable)
        assertTrue(of(known) is VoiceHint.NameThem)
    }

    @Test fun theListOfVoices() {
        assertEquals(VoiceHints.Samples("샘플 5개 · 확인 3 · 자동 2", "마이크 4 · 통화 1", null), VoiceHints.samples(3, 2, 4, 1))
        assertEquals("통화에서도 알아보려면 통화 녹음에서 한 번 확인해 주세요", VoiceHints.samples(1, 0, 1, 0).hint)
        assertTrue("통화가 아닌 녹음" in VoiceHints.samples(1, 0, 0, 1).hint!!)
        assertNull(VoiceHints.samples(0, 0, 0, 0).hint)
        // Calls are never reinforced on their own; nothing here may say so.
        listOf(1 to 0, 0 to 1).forEach { (m, c) -> assertFalse("자동" in VoiceHints.samples(1, 0, m, c).hint!!) }
    }
}
