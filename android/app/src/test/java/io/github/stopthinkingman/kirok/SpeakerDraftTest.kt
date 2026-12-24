package io.github.stopthinkingman.kirok

import androidx.compose.runtime.saveable.SaverScope
import io.github.stopthinkingman.kirok.ui.detail.SpeakerDraft
import io.github.stopthinkingman.kirok.voice.VoiceHint
import io.github.stopthinkingman.kirok.voice.VoiceHints
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Names typed in the speaker sheet stay with their speaker, whatever happens to the screen or to the list. */
class SpeakerDraftTest {
    private val stored = mapOf("speaker_1" to "가람")
    private val two = listOf("speaker_1", "speaker_2")
    private val new = SpeakerDraft("k")

    /** What a rotation, theme, font or size change does to the sheet. */
    private fun remade(d: SpeakerDraft): SpeakerDraft =
        SpeakerDraft.Saver.restore(with(SpeakerDraft.Saver) { SaverScope { v -> v is java.io.Serializable }.save(d) }!!)!!

    @Test fun `typed names and the cursor survive a new activity with the same speaker`() {
        val d = new.focus("speaker_2").type("speaker_2", "나래", stored).merge("speaker_1", "speaker_2", "화자 2", stored).handle("speaker_1")
        val back = remade(d).kept("k", two)
        assertEquals(d, back)
        assertEquals("speaker_2" to "speaker_2", back.field to back.target)
        assertEquals("나래", back.value("speaker_2", stored))
        assertEquals("가람", back.value("speaker_1", stored))
        assertEquals(new, remade(new))
    }

    @Test fun `another order or one more speaker moves nothing`() {
        val d = remade(new.focus("speaker_2").type("speaker_2", "나래", stored)).kept("k", listOf("speaker_9", "speaker_2", "speaker_1"))
        assertEquals("", d.value("speaker_9", stored))
        assertEquals("speaker_2", d.field)
        assertEquals(mapOf("speaker_2" to "나래"), d.toSave())
        assertFalse(d.dropped)
    }

    @Test fun `separated again, nothing typed goes to anyone`() {
        val d = remade(new.focus("speaker_2").type("speaker_1", "다온", stored).type("speaker_2", "나래", stored)).kept("k", listOf("speaker_3", "speaker_4", "speaker_5"))
        assertEquals(emptyMap<String, String>(), d.toSave())
        assertNull(d.field); assertNull(d.target)
        assertTrue(d.dropped)
        for (sp in listOf("speaker_3", "speaker_4", "speaker_5")) assertEquals("", d.value(sp, emptyMap()))
    }

    /** speaker_1 of a new transcription is someone else. */
    @Test fun `the same ids of another transcript get nothing`() {
        val d = new.focus("speaker_1").type("speaker_1", "다온", stored).kept("other", two)
        assertEquals(SpeakerDraft("other", dropped = true), d)
        assertFalse(new.kept("other", two).dropped)
    }

    @Test fun `a name that arrives meanwhile is shown and is not saved as typed`() {
        val d = new.type("speaker_2", "나래", stored)
        val now = stored + ("speaker_1" to "라온") + ("speaker_2" to "마루")
        assertEquals("라온", d.value("speaker_1", now))
        assertEquals("what the user typed stands", "나래", d.value("speaker_2", now))
        assertEquals(mapOf("speaker_2" to "나래"), d.toSave())
    }

    @Test fun `typing the stored name again is no change, clearing it is one`() {
        assertEquals(new, new.type("speaker_1", "가", stored).type("speaker_1", "가람", stored))
        assertEquals(mapOf("speaker_1" to ""), new.type("speaker_1", "", stored).toSave())
    }

    @Test fun `joined speakers are both saved, a confirmed one is not saved twice`() {
        assertEquals(mapOf("speaker_1" to "가람", "speaker_2" to "가람"), new.merge("speaker_2", "speaker_1", "화자 1", stored).toSave())
        assertEquals(mapOf("speaker_1" to "화자 2", "speaker_2" to "화자 2"), new.merge("speaker_1", "speaker_2", "화자 2", stored).toSave())
        assertEquals(emptyMap<String, String>(), new.handle("speaker_1").toSave())
        assertEquals("changed after it was confirmed", mapOf("speaker_1" to "다온"), new.handle("speaker_1").type("speaker_1", "다온", stored).toSave())
    }

    @Test fun `what follows a button in the same sheet is saved`() {
        val told = SpeakerDraft("k").handle("speaker_1") // "맞아요" or "내 목소리로 등록"
        val stored = mapOf("speaker_1" to "나", "speaker_2" to "나래")
        assertEquals("another name", mapOf("speaker_1" to "다온"), told.type("speaker_1", "다온", stored).toSave())
        assertEquals("joined", mapOf("speaker_1" to "나래", "speaker_2" to "나래"), told.merge("speaker_1", "speaker_2", "화자 2", stored).toSave())
        assertEquals("joined the other way", mapOf("speaker_1" to "나", "speaker_2" to "나"), told.merge("speaker_2", "speaker_1", "화자 1", stored).toSave())
        assertEquals("the last word counts", mapOf("speaker_1" to "다온"), told.type("speaker_1", "다온", stored).handle("speaker_2").toSave())
    }

    @Test fun `the voice is registered only once it is known that it may be stored`() {
        assertEquals(listOf(SpeakerDraft.SelfTap.WAIT, SpeakerDraft.SelfTap.CONSENT, SpeakerDraft.SelfTap.REGISTER), listOf(null, false, true).map(SpeakerDraft::selfTap))
    }

    @Test fun `leaving one field does not take the cursor from another`() {
        val d = new.focus("speaker_1").focus("speaker_2")
    }

    @Test fun `which side is me is asked anew after another separation`() {
        val hint = VoiceHint.WhoIsMe(two.map { VoiceHint.Side(it, it, null, "") }, null)
        assertTrue(VoiceHints.stands(hint, listOf("speaker_2", "speaker_1", null.orEmpty())))
        assertFalse(VoiceHints.stands(hint, listOf("speaker_2", "speaker_3")))
        assertEquals("speaker_2", VoiceHints.picked(hint, "speaker_2"))
        assertNull(VoiceHints.picked(hint, "speaker_7"))
        assertNull(VoiceHints.picked(hint, null))
    }

    @Test fun `a listed voice is registered only while it is that speaker's`() {
        val row = VoiceLearnRules.Unregistered(1, "speaker_1", "화자 1", "t", 0, 9_000, 1_000, 6_000, null)
        fun u(sp: String, from: Long = 0, to: Long = 8_000) = listOf(VoiceLearnRules.Utterance(sp, from, to))
        assertTrue(VoiceLearnRules.same(row, u("speaker_1")))
        assertFalse(VoiceLearnRules.same(row, u("speaker_3")))
        assertFalse("the id is there, for other words", VoiceLearnRules.same(row, u("speaker_1", 20_000, 30_000) + u("speaker_2")))
    }

    @Test fun `names the app gave are marked until the user confirms or changes them`() {
        val names = mapOf("speaker_1" to "가람", "speaker_2" to "나래", "speaker_3" to "다온", "speaker_4" to "라온", "speaker_5" to "")
        fun auto(d: SpeakerDraft, sp: String) = d.auto(sp, names, ai = setOf("speaker_1", "speaker_5"), learned = setOf("speaker_2"), found = setOf("speaker_2", "speaker_3"))
        assertEquals(SpeakerDraft.Auto("자동 · AI 추정", true), auto(new, "speaker_1"))
        assertEquals(SpeakerDraft.Auto("자동 · 목소리로 알아봄", true), auto(new, "speaker_2"))
        assertEquals("nothing was learned from it: nothing to confirm", SpeakerDraft.Auto("자동 · 목소리로 알아봄", false), auto(new, "speaker_3"))
        assertNull("the user's own", auto(new, "speaker_4"))
        assertNull("no name", auto(new, "speaker_5"))
        assertNull(auto(new.handle("speaker_1"), "speaker_1"))
        val edited = new.type("speaker_1", "가람이", names)
        assertEquals("the line stays, or the field loses the cursor", SpeakerDraft.Auto("직접 입력", asks = false, undo = true), auto(edited, "speaker_1"))
        assertEquals("also when it is emptied", true, auto(new.type("speaker_3", "", names), "speaker_3")!!.undo)
        assertEquals(auto(new, "speaker_1") to emptyMap<String, String>(), edited.undo("speaker_1").let { auto(it, "speaker_1") to it.toSave() })
        assertNull("the user's own needs none", auto(new.type("speaker_4", "다온", names), "speaker_4"))
        assertEquals("내 목소리일 수 있어요" to "나래일 수 있어요", SpeakerDraft.maybe("나", true) to SpeakerDraft.maybe("나래", false))
    }
}
