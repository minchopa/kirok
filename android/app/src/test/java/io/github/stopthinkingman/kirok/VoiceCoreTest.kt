package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.summaries.VoiceLabelPolicy
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import io.github.stopthinkingman.kirok.voice.SegmentPicker
import io.github.stopthinkingman.kirok.voice.VoiceAudio
import io.github.stopthinkingman.kirok.voice.VoiceMath
import io.github.stopthinkingman.kirok.voice.VoiceMatcher
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.voice.VoiceThresholds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class SegmentPickerTest {
    private fun u(speaker: String, s: Long, e: Long) = SegmentPicker.Utterance(speaker, s, e)

    @Test
    fun trimsBothEndsAndRequiresSixSecondsTotal() {
        val one = SegmentPicker.pick(listOf(u("A", 0, 4_000)))
        assertTrue(one.picked.isEmpty())
        assertEquals(listOf("A"), one.tooShort)
        val two = SegmentPicker.pick(listOf(u("A", 0, 4_000), u("A", 10_000, 14_000)))
        val a = two.picked.single()
        assertEquals(2, a.spans.size)
        assertEquals(6_800, a.totalMs)
        assertEquals(300, a.spans[0].startMs)
        assertEquals(3_700, a.spans[0].endMs)
    }

    @Test
    fun shortUtterancesAreSkipped() {
        val out = SegmentPicker.pick(listOf(u("A", 0, 2_999), u("A", 10_000, 20_000)))
        val a = out.picked.single()
        assertEquals(1, a.spans.size)
        assertEquals(9_400, a.spans[0].durationMs) // 10 s utterance trimmed 300 ms at both ends
    }

    @Test
    fun overlapAndCloseBoundaryWithOtherSpeakerAreExcluded() {
        val out = SegmentPicker.pick(listOf(
            u("A", 0, 4_000), u("B", 3_900, 7_000), // overlap
            u("A", 10_000, 14_000), u("B", 14_100, 18_000), // 100 ms gap
            u("A", 20_000, 24_000), u("A", 30_000, 34_000),
        ))
        val a = out.picked.single { it.speaker == "A" }
        assertEquals(2, a.spans.size)
        assertEquals(listOf(20_300L, 30_300L), a.spans.map { it.startMs })
        assertTrue(out.picked.none { it.speaker == "B" })
    }

    @Test
    fun boundaryGapExactlyTwoHundredMillisecondsIsAllowed() {
        val out = SegmentPicker.pick(listOf(
            u("A", 0, 5_000), u("A", 10_000, 13_000),
            u("B", 5_200, 8_000),
        ))
        val a = out.picked.single { it.speaker == "A" }
        assertEquals(2, a.spans.size)
    }

    @Test
    fun capsTenSecondsPerSegmentFivePerSpeakerAndFortySecondsTotal() {
        val twelve = SegmentPicker.pick(listOf(u("A", 0, 12_000), u("A", 20_000, 32_000)))
        val seg = twelve.picked.single().spans.first()
        assertEquals(10_000, seg.durationMs)
        assertEquals(1_000, seg.startMs)
        assertEquals(11_000, seg.endMs)

        val utterances = (0 until 6).map { i -> u("A", i * 20_000L, i * 20_000L + 12_000L) }
        val out = SegmentPicker.pick(utterances).picked.single()
        assertTrue(out.spans.size <= SegmentPicker.MAX_PER_SPEAKER)
        assertTrue(out.totalMs <= SegmentPicker.MAX_SPEECH_PER_SPEAKER_MS)
        assertEquals(40_000, out.totalMs)
        assertEquals(4, out.spans.size)
    }
}

class VoiceMatcherTest {
    private fun vec(vararg v: Float) = floatArrayOf(*v)
    private fun profile(id: Long, name: String, vararg samples: VoiceMatcher.Sample) = VoiceMatcher.Profile(id, name, false, samples.toList())
    private fun sample(model: String, channel: String, v: FloatArray) = VoiceMatcher.Sample(model, channel, v)

    @Test
    fun cosineAndConsistencyMath() {
        val a = vec(1f, 0f, 0f)
        val b = vec(0.8f, 0.6f, 0f)
        assertEquals(1.0, VoiceMath.cosine(a, a), 1e-6)
        assertEquals(0.0, VoiceMath.cosine(a, vec(0f, 1f, 0f)), 1e-6)
        assertEquals(0.8, VoiceMath.cosine(a, b), 1e-6)
        val norm = VoiceMath.l2Normalize(vec(3f, 4f))
        assertEquals(1.0, sqrt(norm[0] * norm[0] + norm[1] * norm[1]).toDouble(), 1e-6)
        assertEquals(0.8, VoiceMath.meanPairwiseCosine(listOf(a, b)), 1e-6)
        val mean = VoiceMath.meanNormalized(listOf(vec(1f, 0f), vec(0f, 1f)))
        assertEquals(0.7071, mean[0].toDouble(), 1e-3)
        assertEquals(0.7071, mean[1].toDouble(), 1e-3)
    }

    @Test
    fun defaultThresholdsMatchPlan() {
        val mic = VoiceThresholds.forModel(VoiceModels.DEFAULT_ID, VoiceThresholds.CHANNEL_MIC)
        assertEquals(0.60, mic.autoMin, 0.0)
        assertEquals(0.10, mic.autoMargin, 0.0)
        assertEquals(0.45, mic.candidateMin, 0.0)
        val call = VoiceThresholds.forModel(VoiceModels.DEFAULT_ID, VoiceThresholds.CHANNEL_CALL)
        assertEquals(0.65, call.autoMin, 0.0)
        assertEquals(0.10, call.autoMargin, 0.0)
        assertEquals(0.50, call.candidateMin, 0.0)
        assertEquals(0.50, VoiceThresholds.CONSISTENCY_MIN, 0.0)
    }

    @Test
    fun autoConfirmRequiresTopScoreMarginAndSameChannel() {
        val model = "m"
        val profiles = listOf(
            profile(1, "A", sample(model, "mic", vec(1f, 0f, 0f))),
            profile(2, "B", sample(model, "mic", vec(0f, 1f, 0f))),
        )
        val target = vec(0.8f, 0.6f, 0f) // cos A=0.8, cos B=0.6, margin=0.2
        val m = VoiceMatcher.match(target, model, "mic", profiles)
        assertEquals(VoiceMatcher.DECISION_AUTO, m.decision)
        assertEquals(1L, m.profileId)
        assertEquals("A", m.profileName)
        assertEquals(0.8, m.score!!, 1e-6)
        assertEquals(0.6, m.secondScore!!, 1e-6)

        // margin < 0.10 -> candidate only
        val scores = listOf(
            VoiceMatcher.ProfileScore(1, "A", 0.70, true),
            VoiceMatcher.ProfileScore(2, "B", 0.63, true),
        )
        val margin = VoiceMatcher.decide(scores, model, "mic")
        assertEquals(VoiceMatcher.DECISION_CANDIDATE, margin.decision)
        assertEquals(1L, margin.profileId)

        // call thresholds are stricter
        val callScores = listOf(VoiceMatcher.ProfileScore(1, "A", 0.62, true))
        assertEquals(VoiceMatcher.DECISION_CANDIDATE, VoiceMatcher.decide(callScores, model, "call").decision)
        assertEquals(VoiceMatcher.DECISION_AUTO, VoiceMatcher.decide(listOf(VoiceMatcher.ProfileScore(1, "A", 0.66, true)), model, "call").decision)
    }

    @Test
    fun otherChannelMatchIsCandidateOnly() {
        val model = "m"
        val profiles = listOf(profile(1, "A", sample(model, "call", vec(1f, 0f))))
        val m = VoiceMatcher.match(vec(1f, 0f), model, "mic", profiles)
        assertFalse(m.sameChannel)
        assertEquals(VoiceMatcher.DECISION_CANDIDATE, m.decision)
        assertEquals(1L, m.profileId)
        // below candidate threshold -> none
        val none = VoiceMatcher.match(vec(0f, 1f), model, "mic", profiles)
        assertEquals(VoiceMatcher.DECISION_NONE, none.decision)
        assertNull(none.profileId)
    }

    @Test
    fun malformedOrEmptyProfilesGiveNone() {
        val m = VoiceMatcher.match(vec(1f, 0f), "m", "mic", emptyList())
        assertEquals(VoiceMatcher.DECISION_NONE, m.decision)
        assertNull(m.profileId)
        val otherModel = listOf(profile(1, "A", sample("other", "mic", vec(1f, 0f))))
        assertEquals(VoiceMatcher.DECISION_NONE, VoiceMatcher.match(vec(1f, 0f), "m", "mic", otherModel).decision)
    }

    @Test
    fun duplicateAutoConfirmOnOneRecordingKeepsHigherScore() {
        val auto = { id: Long, name: String, score: Double ->
            VoiceMatcher.Match(id, name, score, null, VoiceMatcher.DECISION_AUTO, true)
        }
        val resolved = VoiceMatcher.resolveRecording(
            mapOf(
                "spk0" to auto(1, "민수", 0.82),
                "spk1" to auto(1, "민수", 0.75),
                "spk2" to auto(2, "영희", 0.70),
            ),
        )
        assertEquals(VoiceMatcher.DECISION_AUTO, resolved.getValue("spk0").decision)
        assertEquals(VoiceMatcher.DECISION_CANDIDATE, resolved.getValue("spk1").decision)
        assertEquals(VoiceMatcher.DECISION_AUTO, resolved.getValue("spk2").decision)
    }
}

class VoiceModelsTest {
    @Test
    fun catalogHasThreePinnedCandidatesAndCampplusDefault() {
        assertEquals(3, VoiceModels.candidates.size)
        assertEquals("campplus_zh_cn_16k_common", VoiceModels.default.id)
        assertEquals(3, VoiceModels.candidates.map { it.id }.distinct().size)
        assertEquals(3, VoiceModels.candidates.map { it.fileName }.distinct().size)
        for (m in VoiceModels.candidates) {
            assertTrue(m.id.isNotBlank())
            assertTrue(m.displayName.isNotBlank())
            assertTrue(m.url.startsWith("https://"))
            assertTrue(m.fileName.endsWith(".onnx"))
            assertTrue("sha ${m.sha256}", Regex("^[0-9a-f]{64}$").matches(m.sha256))
            assertTrue(m.sizeBytes > 10_000_000)
            assertTrue(m.license.isNotBlank())
            assertEquals(m, VoiceModels.byId(m.id))
        }
        assertNotNull(VoiceModels.byId(VoiceModels.DEFAULT_ID))
        assertNull(VoiceModels.byId("nope"))
    }

    @Test
    fun voiceSettingsDefaultsAreOffAndChannelsFollowPlan() {
        val d = AppSettings()
        assertFalse(d.voiceIdEnabled)
        assertFalse(d.voiceBackupPc)
        assertEquals(VoiceModels.DEFAULT_ID, d.voiceModelId)
        assertEquals(VoiceThresholds.CHANNEL_CALL, VoiceAudio.channelFor(RecordingSource.CALL, 48_000))
        assertEquals(VoiceThresholds.CHANNEL_CALL, VoiceAudio.channelFor(RecordingSource.VOICE, 8_000))
        assertEquals(VoiceThresholds.CHANNEL_MIC, VoiceAudio.channelFor(RecordingSource.VOICE, 16_000))
    }
}

class VoiceStoreVectorTest {
    @Test
    fun vectorBlobRoundTripIsLittleEndianFloat32() {
        val v = floatArrayOf(0.25f, -1.5f, 3.0f, 0.0f)
        val bytes = VoiceStore.encodeVector(v)
        assertEquals(16, bytes.size)
        assertEquals(0x00, bytes[0].toInt() and 0xff) // 0.25f little endian: 00 00 80 3e
        assertEquals(0x3e, bytes[3].toInt() and 0xff)
        val decoded = VoiceStore.decodeVector(bytes, 4)
        for (i in v.indices) assertEquals(v[i], decoded[i], 0f)
        assertTrue(runCatching { VoiceStore.decodeVector(bytes, 3) }.isFailure)
    }
}

class VoiceLabelPolicyTest {
    @Test
    fun userAndVoiceAliasesAreLockedButAiIsNot() {
        val rows = listOf(
            SpeakerAliasEntity(1, "spk0", "나", "user"),
            SpeakerAliasEntity(1, "spk1", "민수", "voice", 3),
            SpeakerAliasEntity(1, "spk2", "철수", "ai"),
        )
        assertEquals(mapOf("spk0" to "나", "spk1" to "민수"), VoiceLabelPolicy.locked(rows))
        assertTrue(VoiceLabelPolicy.isLocked(rows, "spk1"))
        assertFalse(VoiceLabelPolicy.isLocked(rows, "spk2"))
    }

    @Test
    fun aiSameNamePromotesCandidateOtherwiseKeepsAiName() {
        val cand = VoiceLabelPolicy.Candidate(7, "민수")
        val same = VoiceLabelPolicy.decide(" 민수 ", cand)
        assertEquals(VoiceLabelPolicy.ORIGIN_VOICE, same.origin)
        assertEquals(7L, same.profileId)
        assertEquals("민수", same.name)
        assertTrue(same.promote)
        val different = VoiceLabelPolicy.decide("다른이름", cand)
        assertEquals(VoiceLabelPolicy.ORIGIN_AI, different.origin)
        assertNull(different.profileId)
        assertEquals("다른이름", different.name)
        assertFalse(different.promote)
        val none = VoiceLabelPolicy.decide("철수", null)
        assertEquals(VoiceLabelPolicy.ORIGIN_AI, none.origin)
        assertFalse(none.promote)
    }
}

/** Security boundary: summary/ask wire requests never carry voice vectors or profile keys. */
class VoiceBoundaryTest {
    private fun keys(e: JsonElement): Set<String> = when (e) {
        is JsonObject -> e.keys + e.values.flatMap(::keys)
        is JsonArray -> e.flatMap(::keys).toSet()
        else -> emptySet()
    }

    @Test
    fun summaryRequestHasNoVoiceVectorOrProfileKeys() {
        val request = SummaryRequest(
            idempotencyKey = "k",
            provider = "",
            fallbackOrder = listOf("claude"),
            template = "meeting",
            transcript = "[00:00] 민수: 안녕하세요",
            meta = SummaryMeta(titleHint = "회의", durationSec = 60.0, speakers = listOf("민수")),
            speakerIds = listOf("화자 2"),
        )
        val json = Json { explicitNulls = false; encodeDefaults = false; ignoreUnknownKeys = true }
        val keys = keys(json.encodeToJsonElement(SummaryRequest.serializer(), request))
        val forbidden = setOf("vector", "embedding", "voice", "voice_vector", "voice_samples", "profile_id", "similarity", "score")
        assertEquals(emptySet<String>(), keys intersect forbidden)
    }
}
