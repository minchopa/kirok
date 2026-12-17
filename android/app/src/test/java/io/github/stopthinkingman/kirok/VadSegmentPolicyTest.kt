package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.network.stt.ondevice.VadSegmentPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VadSegmentPolicyTest {
    @Test fun splitsAtModelMaximumAndPreservesSamplesAndTimestamps() {
        val samples = FloatArray(16000 * 65) { it.toFloat() / 1000f }
        val pieces = VadSegmentPolicy.split(startSample = 16000 * 3L, samples = samples, sampleRate = 16000, maxMs = 28_000)
        assertEquals(3, pieces.size)
        assertTrue(pieces.all { it.samples.size <= 28_000 * 16 })
        assertArrayEquals(samples.copyOfRange(0, 28_000 * 16), pieces[0].samples, 0f)
        assertEquals(16000L * 3, pieces[0].startSample)
        assertEquals(16000L * 3 + 28_000 * 16, pieces[1].startSample)
        assertEquals(16000L * 3 + 56_000 * 16, pieces[2].startSample)
        val rebuilt = FloatArray(samples.size)
        var off = 0
        for (p in pieces) { System.arraycopy(p.samples, 0, rebuilt, off, p.samples.size); off += p.samples.size }
        assertArrayEquals(samples, rebuilt, 0f)
    }

    @Test fun shortSegmentsArePaddedOnlyForModelsThatNeedIt() {
        val short = floatArrayOf(0.1f, 0.2f, 0.3f)
        val padded = VadSegmentPolicy.padToMin(short, 16000, 1600)
        assertEquals(1600 * 16, padded.size)
        assertEquals(0.1f, padded[0], 0f)
        assertEquals(0.3f, padded[2], 0f)
        assertEquals(0f, padded[3], 0f)
        assertEquals(0f, padded.last(), 0f)
        val longer = FloatArray(30_000) { 1f }
        assertTrue(VadSegmentPolicy.padToMin(longer, 16000, 1600) === longer)
        assertTrue(VadSegmentPolicy.padToMin(short, 16000, 0) === short)
    }

    @Test fun catalogCarriesPerModelCaps() {
        val file = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
            .map { File(it) }.first { it.isFile }
        val c = SttCatalog.parse(file.readText())!!
        for (id in listOf("sense-voice-2024-07-17", "whisper-tiny", "whisper-large-v3-turbo")) {
            assertTrue(id, c.model(id)!!.maxSegmentMs < 30_000)
        }
        assertEquals(1600, c.model("nemotron-3.5-asr-streaming-0.6b")!!.minSegmentMs)
        assertEquals(0, c.model("sense-voice-2024-07-17")!!.minSegmentMs)
    }
}
