package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class RecorderFilenameParserTest {
    @Test fun callFolderOverridesVoiceSequence() {
        for (path in listOf("Call/", "Recordings/Call/", "통화 녹음/", "Call Recordings/archive/")) {
            for (name in listOf("음성 001.m4a", "Voice 001.m4a")) {
                val parsed = RecorderFilenameParser.parse(name, path)
                assertEquals(RecordingSource.CALL, parsed.source)
                assertNull(parsed.index)
            }
        }
    }
    @Test
    fun koreanCallRecording() {
        val p = RecorderFilenameParser.parse("통화 녹음 홍길동_241213_153012.m4a")
        assertEquals(RecordingSource.CALL, p.source)
        assertEquals("홍길동", p.counterpart)
        assertEquals(LocalDateTime.of(2024, 12, 13, 15, 30, 12), p.recordedAt)
    }

    @Test
    fun englishCallRecordingWithPhoneNumberAndSpaces() {
        val p = RecorderFilenameParser.parse("Call recording 010-1234-5678_250101_090000.m4a")
        assertEquals(RecordingSource.CALL, p.source)
        assertEquals("010-1234-5678", p.counterpart)
        assertEquals(LocalDateTime.of(2025, 1, 1, 9, 0, 0), p.recordedAt)

        val q = RecorderFilenameParser.parse("통화 녹음 김 팀장_님_251231_235959.m4a")
        assertEquals("김 팀장_님", q.counterpart)
        assertEquals(LocalDateTime.of(2025, 12, 31, 23, 59, 59), q.recordedAt)
    }

    @Test
    fun invalidDateStillCallButNoTimestamp() {
        val p = RecorderFilenameParser.parse("통화 녹음 홍길동_241399_153012.m4a")
        assertEquals(RecordingSource.CALL, p.source)
        assertEquals("홍길동", p.counterpart)
        assertNull(p.recordedAt)
    }

    @Test
    fun voiceRecorderNames() {
        val p = RecorderFilenameParser.parse("음성 012.m4a")
        assertEquals(RecordingSource.VOICE, p.source)
        assertEquals(12, p.index)
        assertNull(p.counterpart)
        assertEquals(3, RecorderFilenameParser.parse("Voice 003.m4a").index)
    }

    @Test
    fun unknownNameUsesFolder() {
        assertEquals(RecordingSource.CALL, RecorderFilenameParser.parse("something.m4a", "Recordings/Call/").source)
        assertEquals(RecordingSource.VOICE, RecorderFilenameParser.parse("something.m4a", "Recordings/Voice Recorder/").source)
        assertTrue(RecorderFilenameParser.isCallFolder("Recordings/Call"))
        assertFalse(RecorderFilenameParser.isCallFolder("Recordings/Voice Recorder/"))
    }
}
