package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpoint
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        File(dir, "$jobId.json").delete()
        File(dir, "$jobId.jsonl").writeText("{\"version\":2,\"jobId\":\"other\",\"modelId\":\"m\"}\n")
        assertNull(store.load(jobId))
        assertNull(store.load("../etc/passwd"))
        assertNull(store.load("short"))
        store.delete("../../bad")
    }

    @Test
    fun appendedSegmentsResumeAndWriteLinearBytes() {
        val dir = Files.createTempDirectory("stt-jobs").toFile()
        val store = SttCheckpointStore(dir)
        val cp = SttCheckpoint(jobId = jobId, modelId = "m", diarizeEnabled = true, diarizeSpeakers = 2)
        store.save(cp)
        val n = 2_000
        for (i in 1..n) store.appendSegment(cp, i * 1000L, "말$i", listOf(TranscriptWord("말$i", i * 1000L - 900, i * 1000L - 100)))
        cp.passComplete = true
        store.saveState(cp)
        val size = File(dir, "$jobId.jsonl").length()
        assertTrue("bytes ${store.bytesWritten} vs file $size", store.bytesWritten <= 2 * size)
        val loaded = store.load(jobId)!!
        assertEquals(n * 1000L, loaded.processedUntilMs)
        assertEquals(n, loaded.words.size)
        assertEquals(cp.text, loaded.text)
        assertTrue(loaded.passComplete)
        assertTrue(loaded.diarizeEnabled)
        assertEquals(2, loaded.diarizeSpeakers)
        assertNull(loaded.diarizeNote)
    }

    @Test
    fun tornLastLineIsDroppedAndAppendContinues() {
        val dir = Files.createTempDirectory("stt-jobs").toFile()
        val store = SttCheckpointStore(dir)
        val cp = SttCheckpoint(jobId = jobId, modelId = "m")
        store.save(cp)
        store.appendSegment(cp, 1000, "하나", listOf(TranscriptWord("하나", 0, 900)))
        store.appendSegment(cp, 2000, "둘", listOf(TranscriptWord("둘", 1000, 1900)))
        val f = File(dir, "$jobId.jsonl")
        // Kill in the middle of the third line.
        f.appendText("{\"endMs\":3000,\"text\":\"셋")
        val loaded = store.load(jobId)!!
        assertEquals(2000, loaded.processedUntilMs)
        assertEquals("하나 둘", loaded.text)
        assertTrue(f.readText().endsWith("\n"))
        store.appendSegment(loaded, 3000, "셋", listOf(TranscriptWord("셋", 2000, 2900)))
        val again = store.load(jobId)!!
        assertEquals("하나 둘 셋", again.text)
        assertEquals(3, again.words.size)
    }

    @Test
    fun version1FileStillResumesAndContinuesAsVersion2() {
        val dir = Files.createTempDirectory("stt-jobs").toFile()
        File(dir, "$jobId.json").writeText(
            "{\"version\":1,\"jobId\":\"$jobId\",\"modelId\":\"sense-voice-2024-07-17\",\"processedUntilMs\":2400," +
                "\"text\":\"안녕 하세요\",\"words\":[{\"text\":\"안녕\",\"startMs\":100,\"endMs\":900}," +
                "{\"text\":\"하세요\",\"startMs\":1300,\"endMs\":2300}],\"diarized\":false,\"diarizeEnabled\":true,\"diarizeSpeakers\":0}"
        )
        val store = SttCheckpointStore(dir)
        val cp = store.load(jobId)!!
        assertEquals(2400, cp.processedUntilMs)
        assertEquals("안녕 하세요", cp.text)
        assertEquals(2, cp.words.size)
        assertTrue(cp.diarizeEnabled)
        assertTrue(!File(dir, "$jobId.json").exists())
        store.appendSegment(cp, 3600, "반갑습니다", listOf(TranscriptWord("반갑습니다", 2500, 3500)))
        val again = store.load(jobId)!!
        assertEquals("안녕 하세요 반갑습니다", again.text)
        assertEquals(3600, again.processedUntilMs)
        store.delete(jobId)
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun sweepKeepsCheckpointsOfActiveJobsAndDeletesOrphans() = kotlinx.coroutines.runBlocking<Unit> {
        val dir = Files.createTempDirectory("stt-jobs").toFile()
        val store = SttCheckpointStore(dir)
        val now = 2_000_000_000_000L
        val day = 24 * 3_600_000L
        fun put(name: String, ageMs: Long) = File(dir, name).apply { writeText("x"); setLastModified(now - ageMs) }
        val orphan = "11111111-2a3d-4e5f-9a8b-7c6d5e4f3a2b"
        val fresh = "22222222-2a3d-4e5f-9a8b-7c6d5e4f3a2b"
        // Interrupted long ago and still waiting (charging, retry): never swept, whatever its age.
        put("$jobId.jsonl", 30 * day)
        put("$orphan.jsonl", day); put("$orphan.jsonl.tmp", day); put("$orphan.json", day); put("$orphan.json.tmp", day)
        put("$fresh.jsonl", 1_000) // just written, its row not yet
        put("notes.txt", day)
        assertEquals(4, store.sweepOrphans(now) { listOf("dev:$jobId") })
        assertEquals(setOf("$jobId.jsonl", "$fresh.jsonl", "notes.txt"), dir.list()!!.toSet())
        // The rows could not be read: nothing is deleted.
        runCatching { store.sweepOrphans(now + day) { error("db") } }
        assertEquals(3, dir.list()!!.size)
    }
}
