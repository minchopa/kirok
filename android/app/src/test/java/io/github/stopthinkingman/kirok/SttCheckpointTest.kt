package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpoint
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SttCheckpointTest {
    private val jobId = "0b6f5e1c-2a3d-4e5f-9a8b-7c6d5e4f3a2b"

    @Test
    fun roundTripAppendAndDelete() {
        val dir = File(Files.createTempDirectory("stt-jobs").toFile(), "nested")
        val store = SttCheckpointStore(dir)
        assertNull(store.load(jobId))
        var cp = SttCheckpoint(jobId = jobId, modelId = "sense-voice-2024-07-17")
        cp = cp.append(1200, "안녕", listOf(TranscriptWord("안녕", 100, 900)))
        cp = cp.append(2400, "하세요", listOf(TranscriptWord("하세요", 1300, 2300)))
        store.save(cp)
        val loaded = store.load(jobId)!!
        assertEquals("sense-voice-2024-07-17", loaded.modelId)
        assertEquals(2400, loaded.processedUntilMs)
        assertEquals("안녕 하세요", loaded.text)
        assertEquals(2, loaded.words.size)
        assertEquals(TranscriptWord("하세요", 1300, 2300), loaded.words[1])
        assertEquals(2400, loaded.append(100, "무시", emptyList()).processedUntilMs)
        store.delete(jobId)
        assertNull(store.load(jobId))
    }

    @Test
    fun corruptAndUnsafeJobIdsReturnNull() {
        val dir = Files.createTempDirectory("stt-jobs").toFile()
        val store = SttCheckpointStore(dir)
        File(dir, "$jobId.json").writeText("{not json")
        assertNull(store.load(jobId))
        assertNull(store.load("../etc/passwd"))
        assertNull(store.load("short"))
        store.delete("../../bad")
    }
}
