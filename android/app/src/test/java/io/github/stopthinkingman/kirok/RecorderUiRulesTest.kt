package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.recorder.RecorderService.Status
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules.Center
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderUiRulesTest {
    @Test fun timerTruncatesTenthsAndGrowsPastAnHour() {
        assertEquals("00:00.0", RecorderUiRules.timer(0))
        assertEquals("00:00.0", RecorderUiRules.timer(-5))
        assertEquals("04:28.6", RecorderUiRules.timer(268_699))
        assertEquals("59:59.9", RecorderUiRules.timer(3_599_999))
        assertEquals("1:00:00.0", RecorderUiRules.timer(3_600_000))
        assertEquals("12:03:07.4", RecorderUiRules.timer(((12 * 60 + 3) * 60 + 7) * 1000L + 450))
    }

    @Test fun statusMapsToPillCenterAndTrailing() {
        assertNull(RecorderUiRules.pill(Status.IDLE))
        assertEquals(Tone.RED, RecorderUiRules.pill(Status.RECORDING)?.tone)
        assertEquals("녹음 중", RecorderUiRules.pill(Status.RECORDING)?.label)
        assertEquals(Tone.ORANGE, RecorderUiRules.pill(Status.PAUSED)?.tone)
        assertEquals(Tone.GRAY, RecorderUiRules.pill(Status.SAVING)?.tone)
        assertEquals(Center.RECORD, RecorderUiRules.center(Status.IDLE))
        assertEquals(Center.STOP, RecorderUiRules.center(Status.RECORDING))
        assertEquals(Center.STOP, RecorderUiRules.center(Status.PAUSED))
        assertEquals(Center.BUSY, RecorderUiRules.center(Status.STARTING))
        assertEquals(Center.BUSY, RecorderUiRules.center(Status.SAVING))
        assertEquals("취소", RecorderUiRules.trailing(Status.IDLE))
        assertEquals("완료", RecorderUiRules.trailing(Status.PAUSED))
        assertNull(RecorderUiRules.trailing(Status.SAVING))
    }

    @Test fun subtitleFollowsAutoTranscribe() {
        assertEquals("12월 19일 오후 1:04 · 자동 전사 대기", RecorderUiRules.subtitle(Status.RECORDING, "12월 19일 오후 1:04", true))
        assertEquals("d · 저장 후 직접 전사", RecorderUiRules.subtitle(Status.PAUSED, "d", false))
        assertEquals("d · 녹음 후 자동으로 전사돼요", RecorderUiRules.subtitle(Status.IDLE, "d", true))
        assertEquals("d · 저장하는 중", RecorderUiRules.subtitle(Status.SAVING, "d", true))
    }

    @Test fun barsAreClampedAndCapped() {
        assertEquals(RecorderUiRules.MIN_BAR, RecorderUiRules.barFraction(0f))
        assertEquals(0.5f, RecorderUiRules.barFraction(0.25f), 1e-6f)
        assertEquals(1f, RecorderUiRules.barFraction(3f))
        var h = emptyList<Float>()
        repeat(RecorderUiRules.MAX_BARS + 10) { h = RecorderUiRules.append(h, it / 1000f) }
        assertEquals(RecorderUiRules.MAX_BARS, h.size)
        assertTrue(h.last() > h.first()) // newest last
    }
}
