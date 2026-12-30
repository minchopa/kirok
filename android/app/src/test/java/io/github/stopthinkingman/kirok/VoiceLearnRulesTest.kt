package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.voice.VoiceLearnRules
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Plan
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.RecordingInput
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.SpeakerState
import io.github.stopthinkingman.kirok.voice.VoiceLearnRules.Utterance
import io.github.stopthinkingman.kirok.voice.VoiceMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceLearnRulesTest {
    private fun plan(
        name: String = "김민수", label: String = "화자 2", enabled: Boolean = true, ready: Boolean = true,
        stored: String? = null, audio: Boolean = true, speech: Long = 8_000,
    ) = VoiceLearnRules.plan(name, label, enabled, ready, stored, audio, speech)

    // ---- auto-learn on rename: skip conditions

    @Test fun planSkipsBlankAndDefaultNames() {
        assertEquals(Plan.SKIP_BLANK_NAME, plan(name = "  "))
        assertEquals(Plan.SKIP_DEFAULT_LABEL, plan(name = "화자 2"))
        assertEquals(Plan.SKIP_DEFAULT_LABEL, plan(name = "화자3", label = "화자 2"))
        assertEquals(Plan.SKIP_DEFAULT_LABEL, plan(name = "화자 A"))
        assertEquals(Plan.SKIP_DEFAULT_LABEL, plan(name = "Speaker 1", label = "Speaker 1"))
        assertEquals(Plan.EXTRACT, plan(name = "화자님"))
    }

    @Test fun planSkipsWhenVoiceIdUnusable() {
        assertEquals(Plan.SKIP_DISABLED, plan(enabled = false))
        assertEquals(Plan.SKIP_MODEL_MISSING, plan(ready = false))
    }

    @Test fun storedVectorWinsEvenWithoutAudio() {
        assertEquals(Plan.USE_STORED, plan(stored = VoiceMatcher.DECISION_NONE, audio = false, speech = 0))
        assertEquals(Plan.USE_STORED, plan(stored = VoiceMatcher.DECISION_CANDIDATE))
        assertEquals(Plan.EXTRACT, plan(stored = VoiceMatcher.DECISION_UNRELIABLE))
    }

    @Test fun extractionNeedsAudioAndEnoughSpeech() {
        assertEquals(Plan.SKIP_NO_AUDIO, plan(audio = false))
        assertEquals(Plan.SKIP_TOO_SHORT, plan(speech = VoiceLearnRules.MIN_SPEECH_MS - 1))
        assertEquals(Plan.EXTRACT, plan(speech = VoiceLearnRules.MIN_SPEECH_MS))
    }

    // ---- spans

    @Test fun spansDropShortOverlappingAndTrim() {
        val u = listOf(
            Utterance("A", 0, 1_000), // too short
            Utterance("A", 2_000, 6_000), // ok → trimmed to 2.2–5.8 s
            Utterance("B", 6_300, 7_000), // B's own, outside the 200 ms gap
            Utterance("A", 8_000, 12_000), // overlaps B below
            Utterance("B", 11_000, 13_000),
            Utterance("A", 13_150, 16_000), // within 200 ms gap of B → blocked
            Utterance(null, 20_000, 30_000), // no speaker: ignored
        )
        val s = VoiceLearnRules.spansFor(u, "A")
        assertEquals(1, s.spans.size)
        assertEquals(2_200L, s.spans[0].startMs)
        assertEquals(5_800L, s.spans[0].endMs)
        assertEquals(3_600L, s.totalMs)
    }

    @Test fun spansCapLengthCountAndTotal() {
        val long = VoiceLearnRules.spansFor(listOf(Utterance("A", 0, 30_000)), "A")
        assertEquals(VoiceLearnRules.MAX_SPAN_MS, long.totalMs)
        val many = VoiceLearnRules.spansFor((0 until 10).map { Utterance("A", it * 20_000L, it * 20_000L + 15_000) }, "A")
        assertEquals(4, many.spans.size) // 4 × 10 s reaches the 40 s total first
        assertEquals(VoiceLearnRules.MAX_TOTAL_MS, many.totalMs)
        assertEquals(many.spans.sortedBy { it.startMs }, many.spans)
        val short = VoiceLearnRules.spansFor((0 until 10).map { Utterance("A", it * 10_000L, it * 10_000L + 3_400) }, "A")
        assertEquals(VoiceLearnRules.MAX_SPANS, short.spans.size)
        assertEquals(15_000L, short.totalMs)
    }

    // ---- one-tap chip

    private val me = SpeakerState("S1", "나", 1L, VoiceMatcher.DECISION_AUTO, 1L)
    private val other = SpeakerState("S2", "", null, VoiceMatcher.DECISION_NONE, null)

    private fun chip(
        enabled: Boolean = true, ready: Boolean = true, call: Boolean = true, counterpart: String? = "김민수",
        speakers: List<SpeakerState> = listOf(me, other), selfIds: Set<Long> = setOf(1L), learnable: Set<String> = setOf("S1", "S2"),
    ) = VoiceLearnRules.oneTapChip(enabled, ready, call, counterpart, speakers, selfIds, setOf("나", "홍길동")) { it in learnable }

    @Test fun chipShownForTwoPersonCallWithKnownPartner() {
        assertEquals(VoiceLearnRules.Chip("S2", "김민수"), chip())
        // My voice only as a candidate still counts as me; the other's alias equal to the partner keeps the chip.
        val candidateMe = me.copy(alias = "", aliasProfileId = null, decision = VoiceMatcher.DECISION_CANDIDATE)
        assertNotNull(chip(speakers = listOf(candidateMe, other.copy(alias = "김민수"))))
        // A profile named after me by alias text only.
        assertNotNull(chip(speakers = listOf(me.copy(aliasProfileId = null, decision = null, matchedProfileId = null), other)))
    }

    @Test fun chipHiddenWhenConditionsFail() {
        assertNull(chip(enabled = false))
        assertNull(chip(ready = false))
        assertNull(chip(call = false))
        assertNull(chip(counterpart = null))
        assertNull(chip(counterpart = "010-0000-0000"))
        assertNull(chip(counterpart = "+82 10 0000 0000"))
        assertNull(chip(selfIds = emptySet()))
        assertNull(chip(speakers = listOf(me, other, other.copy(speaker = "S3"))))
        assertNull(chip(speakers = listOf(other, other.copy(speaker = "S3")))) // my voice not identified
        assertNull(chip(speakers = listOf(me, me.copy(speaker = "S2")))) // both look like me
        assertNull(chip(speakers = listOf(me, other.copy(aliasProfileId = 7L)))) // already remembered
        assertNull(chip(speakers = listOf(me, other.copy(alias = "박지영")))) // named something else
        assertNotNull(chip(speakers = listOf(me, other.copy(alias = "박지영", guessed = true)))) // only the AI said so
        assertNull(chip(speakers = listOf(me, other.copy(decision = VoiceMatcher.DECISION_AUTO, matchedProfileId = 7L))))
        assertNull(chip(speakers = listOf(me, other.copy(decision = VoiceMatcher.DECISION_UNRELIABLE))))
        assertNull(chip(learnable = setOf("S1"))) // only my side could be learned (e.g. partner too short)
        assertNull(chip(counterpart = "홍길동")) // partner has my own profile's name
    }

    @Test fun learnableMatchesPlan() {
        assertTrue(VoiceLearnRules.learnable(VoiceMatcher.DECISION_NONE, audioAvailable = false, usableSpeechMs = 0))
        assertTrue("extracted once more", VoiceLearnRules.learnable(VoiceMatcher.DECISION_UNRELIABLE, true, 60_000))
        assertFalse(VoiceLearnRules.learnable(null, false, 60_000))
        assertFalse(VoiceLearnRules.learnable(null, true, 4_800))
        assertTrue(VoiceLearnRules.learnable(null, true, 5_000))
    }

    // ---- unregistered speakers

    private fun rec(
        id: Long, at: Long, speakers: List<SpeakerState>, audio: Boolean = true, counterpart: String? = null,
        utterances: List<Utterance> = speakers.flatMapIndexed { i, s -> listOf(Utterance(s.speaker, i * 20_000L, i * 20_000L + 8_000)) },
    ) = RecordingInput(id, "녹음 $id", at, audio, counterpart, utterances, speakers, speakers.mapIndexed { i, s -> s.speaker to "화자 ${i + 1}" }.toMap())

    @Test fun unregisteredListsOnlyLearnableOthersNewestFirst() {
        val recs = listOf(
            rec(1, 100, listOf(me, other)),
            rec(2, 300, listOf(me, other), counterpart = "김민수"),
            rec(3, 200, listOf(other), audio = false),
            rec(4, 400, listOf(other.copy(aliasProfileId = 9L), other.copy(speaker = "S3", decision = VoiceMatcher.DECISION_AUTO))),
            rec(5, 500, listOf(other.copy(decision = VoiceMatcher.DECISION_UNRELIABLE))),
            rec(6, 600, listOf(other), utterances = listOf(Utterance("S2", 0, 4_000))), // too little speech
            // My voice matched only as a cross-channel candidate is still me, not someone to register.
            rec(7, 50, listOf(SpeakerState("S1", "", null, VoiceMatcher.DECISION_CANDIDATE, 1L))),
        )
        val out = VoiceLearnRules.unregistered(recs, setOf(1L), setOf("나"))
        assertEquals(listOf(2L to "S2", 1L to "S2"), out.map { it.recordingId to it.speaker })
        val first = out[0]
        assertEquals("화자 2", first.label)
        assertEquals("김민수", first.suggestion) // two-person call with me identified
        assertNull(out[1].suggestion)
        assertTrue(first.previewEndMs - first.previewStartMs <= VoiceLearnRules.PREVIEW_MS)
        assertTrue(first.speechMs >= VoiceLearnRules.MIN_SPEECH_MS)
    }

    @Test fun unregisteredSuggestsTypedAliasAndHonoursLimit() {
        val named = other.copy(alias = "박지영")
        val out = VoiceLearnRules.unregistered(listOf(rec(1, 1, listOf(named))), emptySet(), setOf("나"))
        assertEquals("박지영", out.single().suggestion)
        val many = (1L..20L).map { rec(it, it, listOf(other)) }
        assertEquals(3, VoiceLearnRules.unregistered(many, emptySet(), setOf("나"), limit = 3).size)
    }

    // ---- direct recording: voiced gating

    @Test fun voicedKeepsSpeechAndDropsSilence() {
        val sr = 16_000
        val quiet = java.util.Random(2)
        val x = FloatArray(sr * 4) { (quiet.nextGaussian() * 0.0005).toFloat() } // quiet room
        // 2 s of syllable-like speech (4 Hz envelope) between pauses.
        for (t in sr until sr * 3) x[t] += (0.2 * kotlin.math.abs(sin(2 * PI * 4 * t / sr)) * sin(2 * PI * 220 * t / sr)).toFloat()
        val ms = VoiceLearnRules.voicedMs(x)
        assertTrue("voiced $ms", ms in 1_700L..2_100L)
        assertEquals(0L, VoiceLearnRules.voicedMs(FloatArray(sr * 3))) // silent room
        val rnd = java.util.Random(1)
        val noise = FloatArray(sr * 10) { (rnd.nextGaussian() * 0.01).toFloat() } // steady fan/hum above the floor
        assertEquals(0L, VoiceLearnRules.voicedMs(noise))
        // Microphone warm-up zeros before the noise must not disable the noise floor.
        assertEquals(0L, VoiceLearnRules.voicedMs(FloatArray(sr * 2) + noise))
        val speechInNoise = noise.copyOf().also { for (t in sr * 2 until sr * 8) it[t] += (0.2 * sin(2 * PI * 180 * t / sr)).toFloat() }
        assertTrue(VoiceLearnRules.voicedMs(speechInNoise) in 5_800L..6_100L)
        assertEquals(0L, VoiceLearnRules.voicedMs(FloatArray(100)))
    }

    @Test fun nameProblemAndSameSample() {
        val self = setOf("나", "홍길동")
        assertNotNull(VoiceLearnRules.nameProblem(" ", self))
        assertNotNull(VoiceLearnRules.nameProblem("화자 1", self))
        assertNotNull(VoiceLearnRules.nameProblem("홍길동", self))
        assertNull(VoiceLearnRules.nameProblem("김민수", self))
        val a = floatArrayOf(0.1f, 0.2f, 0.3f)
        assertTrue(VoiceLearnRules.sameSample(a, a.copyOf()))
        assertFalse(VoiceLearnRules.sameSample(a, floatArrayOf(0.3f, 0.2f, 0.1f)))
        assertFalse(VoiceLearnRules.sameSample(a, floatArrayOf(0.1f, 0.2f)))
    }

    /** The AI took the other one for me: the chip would offer my own voice under the partner's name. */
    @Test fun aGuessOfTheAiIsNotMe() {
        val guess = SpeakerState("S1", "나", null, VoiceMatcher.DECISION_NONE, null, guessed = true)
        assertNull(chip(speakers = listOf(guess, other)))
        // My voice was found there as well.
        assertNotNull(chip(speakers = listOf(guess.copy(decision = VoiceMatcher.DECISION_CANDIDATE, matchedProfileId = 1L), other)))
    }
}
