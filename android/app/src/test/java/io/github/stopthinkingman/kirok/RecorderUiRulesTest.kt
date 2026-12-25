package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.MomentEntity
import io.github.stopthinkingman.kirok.recorder.RecorderService.Status
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules.Center
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun onlyARunningRecorderIsReturnedTo() {
        for (s in Status.entries) {
            assertEquals("$s", s != Status.IDLE, RecorderUiRules.returnsToRecorder(s, opened = true))
            assertFalse("$s", RecorderUiRules.returnsToRecorder(s, opened = false))
        }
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

    @Test fun recentMomentChipFormatsKindAndHidesAutoMarks() {
        assertNull(RecorderUiRules.momentChip(null))
        assertEquals("01:05 · 표시", RecorderUiRules.momentChip(MomentEntity(recordingId = 1, tMs = 65_000, origin = MomentEntity.ORIGIN_PLAYBACK)))
        assertEquals("01:05 · 메모 첫 줄", RecorderUiRules.momentChip(MomentEntity(recordingId = 1, tMs = 65_000, text = "  메모   첫 줄\n둘째", origin = MomentEntity.ORIGIN_LIVE)))
        assertEquals("01:05 · 사진", RecorderUiRules.momentChip(MomentEntity(recordingId = 1, tMs = 65_000, text = "사진 메모", photoPath = "1/p.jpg", origin = MomentEntity.ORIGIN_PLAYBACK)))
        assertNull(RecorderUiRules.momentChip(MomentEntity(recordingId = 1, tMs = 65_000, origin = MomentEntity.ORIGIN_AUTO)))
    }

    @Test fun recentMomentListSkipsAutoMarks() {
        val memo = MomentEntity(recordingId = 1, tMs = 65_000, text = "메모", origin = MomentEntity.ORIGIN_LIVE)
        val auto = MomentEntity(recordingId = 1, tMs = 70_000, origin = MomentEntity.ORIGIN_AUTO)
        assertEquals("01:05 · 메모", RecorderUiRules.momentChip(listOf(memo, auto)))
        assertNull(RecorderUiRules.momentChip(listOf(auto)))
        assertNull(RecorderUiRules.momentChip(emptyList()))
    }

    @Test fun `the recorder stays within reach from its start until the file is saved`() {
        assertEquals(Status.entries - Status.IDLE, Status.entries.filter { RecorderUiRules.busy(it) })
        // Whatever the bar shows then has a label.
        Status.entries.filter { RecorderUiRules.busy(it) }.forEach { assertNotNull(it.name, RecorderUiRules.pill(it)) }
    }

    @Test fun `the bar is beside other recordings, not on the recorder itself`() {
        assertTrue(RecorderUiRules.besideRecorder("home"))
        assertTrue(RecorderUiRules.besideRecorder("detail/{id}?t={t}&q={q}&play={play}"))
        for (r in listOf("recorder", "settings", null)) assertFalse(RecorderUiRules.besideRecorder(r))
    }
}
