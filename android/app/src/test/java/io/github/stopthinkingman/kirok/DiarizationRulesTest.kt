package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiarizationRulesTest {
    @Test fun estimatedTimeIncludesDiarizationCost() {
        assertEquals(9, DiarizationRules.estimatedMinutesPerHour(0.15, false))
        assertEquals(36, DiarizationRules.estimatedMinutesPerHour(0.15, true))
        assertEquals(27, DiarizationRules.diarizeExtraMinutesPerHour())
        assertEquals(1, DiarizationRules.estimatedMinutesPerHour(0.0, false))
        assertEquals(27, DiarizationRules.estimatedMinutesPerHour(0.0, true))
        // 60-minute sample on the test tablet: SenseVoice 0.19 + diarization -> about 38 minutes.
        val mb = 1024L * 1024
        assertEquals(38, DiarizationRules.estimateMinutes(3_605_800, 0.19, true, 512 * mb))
        assertEquals(11, DiarizationRules.estimateMinutes(3_605_800, 0.19, false, 512 * mb))
        // Over the heap limit diarization is skipped, so it is not in the estimate.
        assertEquals(23, DiarizationRules.estimateMinutes(7_211_600, 0.19, true, 512 * mb))
    }

    @Test fun assignsByLargestOverlapAndNormalizesLabels() {
        val words = listOf(
            TranscriptWord("하나", 0, 400),
            TranscriptWord("둘", 500, 900),
            TranscriptWord("셋", 1000, 1500),
            TranscriptWord("넷", 2000, 2400),
        )
        val segs = listOf(
            DiarizationRules.Segment(0, 1200, 7),
            DiarizationRules.Segment(1200, 3000, 3),
        )
        val out = DiarizationRules.assignSpeakers(words, segs)
        assertEquals(listOf("speaker_1", "speaker_1", "speaker_2", "speaker_2"), out.map { it.speaker })
        assertEquals(words.map { it.text }, out.map { it.text })
    }

    @Test fun nearestSegmentWhenNoOverlapAndEmptyInputs() {
        val words = listOf(TranscriptWord("앞", 0, 100), TranscriptWord("뒤", 5000, 5200))
        val segs = listOf(
            DiarizationRules.Segment(500, 1000, 1),
            DiarizationRules.Segment(4000, 4500, 2),
        )
        val out = DiarizationRules.assignSpeakers(words, segs)
        assertEquals(listOf("speaker_1", "speaker_2"), out.map { it.speaker })
        assertEquals(emptyList<TranscriptWord>(), DiarizationRules.assignSpeakers(emptyList(), segs))
        assertEquals(words, DiarizationRules.assignSpeakers(words, emptyList()))
        assertEquals(listOf("speaker_1"), DiarizationRules.assignSpeakers(words.take(1), segs).map { it.speaker })
    }

    @Test fun overlapBeatsNearest() {
        val w = TranscriptWord("w", 900, 1300)
        val segs = listOf(
            DiarizationRules.Segment(0, 1100, 5),
            DiarizationRules.Segment(1100, 2000, 9),
        )
        val out = DiarizationRules.assignSpeakers(listOf(w), segs).single()
        assertEquals("speaker_1", out.speaker)
        assertNull(DiarizationRules.assignSpeakers(listOf(w), emptyList()).single().speaker)
    }
}
