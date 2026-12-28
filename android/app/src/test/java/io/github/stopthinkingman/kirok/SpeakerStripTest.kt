package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.detail.SpeakerDraft
import io.github.stopthinkingman.kirok.ui.detail.SpeakerStrip
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan
import io.github.stopthinkingman.kirok.voice.VoiceStatus
import io.github.stopthinkingman.kirok.voice.VoiceStatus.Brief
import io.github.stopthinkingman.kirok.voice.VoiceStatus.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.15.3: the speakers in the header of a recording and the sheet of one of them. */
class SpeakerStripTest {
    private val own = Facts(enabled = true, modelReady = true, plan = Plan.EXTRACT, name = "가람", origin = "user")
    private val ids = listOf("speaker_1", "speaker_2", "speaker_3")

    @Test fun everySpeakerWithNameAndVoice() {
        val stored = mapOf("speaker_1" to "가람", "speaker_2" to "나래")
        val items = SpeakerStrip.items(
            ids, SpeakerLabels.names(ids, stored),
            mapOf("speaker_1" to own.copy(linked = true), "speaker_2" to own.copy(name = "나래"), "speaker_3" to own.copy(name = "", origin = null)), setOf("가람"),
        )
        assertEquals(listOf("가람 등록됨", "나래 미등록", "화자 3 미등록"), items.map { "${it.name} ${it.voice?.label}" })
        assertEquals("화자 3명", SpeakerStrip.count(items.size))
    }

    @Test fun nothingWithoutSpeakersAndNoGuessBeforeItIsKnown() {
        assertTrue(SpeakerStrip.items(emptyList(), emptyMap(), emptyMap(), emptySet()).isEmpty())
        val one = SpeakerStrip.items(listOf("speaker_1"), mapOf("speaker_1" to "화자 1"), emptyMap(), emptySet()).single()
        assertEquals("화자 1", one.name)
        assertEquals(null, one.voice)
    }

    @Test fun theChipFollowsTheVoice() {
        fun brief(f: Facts, registered: Set<String> = emptySet()) = VoiceStatus.brief(f, registered)
        assertEquals(Brief.NOT, brief(own))
        assertEquals(Brief.WORKING, brief(own.copy(working = true)))
        assertEquals(Brief.DONE, brief(own.copy(linked = true)))
        assertEquals(Brief.FAILED, brief(own.copy(failed = Plan.EXTRACT)))
        assertEquals(Brief.FAILED, brief(own.copy(failed = Plan.SKIP_UNRELIABLE)))
        assertEquals("tried again", Brief.WORKING, brief(own.copy(failed = Plan.EXTRACT, working = true)))
        assertEquals("registered from another recording", Brief.PERSON, brief(own, setOf("가람")))
        assertEquals("an old failure is not why", Brief.NOT, brief(own.copy(failed = Plan.EXTRACT, enabled = false)))
        assertEquals(Brief.NOT, brief(own.copy(plan = Plan.SKIP_TOO_SHORT)))
    }

    /** 저장 in the sheet of one speaker: the AI's guess for another one was not on the screen, so it is not taught. */
    @Test fun oneSpeakerSavesNobodyElse() {
        val stored = mapOf("speaker_1" to "가람", "speaker_2" to "나래")
        val now = mapOf("speaker_1" to own.copy(origin = "ai"), "speaker_2" to own.copy(name = "나래", origin = "ai"))
        val draft = SpeakerDraft("k")
        assertEquals(mapOf("speaker_1" to "가람"), VoiceStatus.keep(now, emptySet(), draft.untouched(stored, listOf("speaker_1"))))
        assertEquals("all of them were shown", stored, VoiceStatus.keep(now, emptySet(), draft.untouched(stored)))
        val typed = draft.type("speaker_1", "다온", stored)
        assertEquals(mapOf("speaker_1" to "다온"), typed.toSave())
        assertEquals(emptyMap<String, String>(), typed.untouched(stored, listOf("speaker_1")))
    }

    @Test fun linesOnlyWhereThereIsRoom() {
        assertTrue(SpeakerStrip.wraps(3, 600f, 1f))
        assertFalse("too many", SpeakerStrip.wraps(5, 600f, 1f))
        assertTrue("130%", SpeakerStrip.wraps(3, 600f, 1.3f))
        assertFalse("larger font", SpeakerStrip.wraps(3, 600f, 1.6f))
        assertTrue("tablet", SpeakerStrip.wraps(8, 1000f, 1.3f))
    }

    @Test fun whatOneSpeakerSays() {
        fun u(i: Int, sp: String?, text: String = "말 $i") = EffectiveUtterance(i, sp, sp, i * 1000L, i * 1000L + 900, i, i + 1, text, text, textEdited = false, speakerEdited = false)
        val all = listOf(u(0, "A"), u(1, "B"), u(2, "A", " "), u(3, null), u(4, "A"))
        val said = SpeakerStrip.said(all, "A")
        assertEquals("in order, nothing blank, nobody else", listOf(0, 4), said.map { it.wordStart })
        assertEquals(1, SpeakerStrip.playingLine(said, 4_500))
        assertEquals("B speaks", -1, SpeakerStrip.playingLine(said, 1_500))
        assertEquals("over", -1, SpeakerStrip.playingLine(said, 4_900))
        assertTrue(SpeakerStrip.said(all, "C").isEmpty())
        assertEquals(-1, SpeakerStrip.playingLine(emptyList(), 0))
    }
}
