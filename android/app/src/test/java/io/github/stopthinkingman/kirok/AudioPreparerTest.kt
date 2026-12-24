package io.github.stopthinkingman.kirok

import android.media.AudioFormat
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.stt.AudioCopy
import io.github.stopthinkingman.kirok.network.stt.AudioPreparer
import io.github.stopthinkingman.kirok.network.stt.DecodedPcm
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.network.stt.OpusFrames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** AudioPreparer's copy-to-cache step must stay bounded in both size and free space. */
class AudioPreparerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun copyKeepsBytesAndEnforcesMaxSize() {
        val data = ByteArray(100_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        assertEquals(data.size.toLong(), AudioCopy.copy(ByteArrayInputStream(data), out))
        assertArrayEquals(data, out.toByteArray())

        val big = ByteArrayOutputStream()
        val e = runCatching { AudioCopy.copy(ByteArrayInputStream(data), big, maxBytes = 50_000) }.exceptionOrNull()
        assertTrue(e is EngineException)
        assertEquals(AudioCopy.TOO_LARGE, e?.message)
        assertTrue(big.size() <= 50_000)
    }

    @Test fun copyEnforcesFreeSpaceBeforeAndDuringCopy() {
        val data = ByteArray(100_000) { 7 }
        val before = runCatching {
            AudioCopy.copy(ByteArrayInputStream(data), ByteArrayOutputStream(), freeBytes = { 10 }, minFree = 100)
        }.exceptionOrNull()
        assertTrue(before is EngineException)
        assertEquals(AudioCopy.NO_SPACE, before?.message)

        var free = 1_000L
        val shrinking = object : InputStream() {
            var left = 100_000L
            override fun read(): Int = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = minOf(len.toLong(), left).toInt()
                left -= n
                free -= n
                return n
            }
        }
        val during = runCatching {
            AudioCopy.copy(
                shrinking, ByteArrayOutputStream(), maxBytes = 200_000, minFree = 1_000,
                freeBytes = { free }, checkEvery = 1_000,
            )
        }.exceptionOrNull()
        assertTrue(during is EngineException)
        assertEquals(AudioCopy.NO_SPACE, during?.message)
    }

    private fun buffer(bytes: Int, fill: ByteBuffer.() -> Unit) = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).apply(fill)
    private fun ShortBuffer.all() = ShortArray(remaining()) { get() }

    @Test fun onlyTheOutputsOwnBytesAreRead() {
        val b = buffer(12) { for (v in listOf(9, 1, 2, 3, 9, 9)) putShort(v.toShort()) } // the position is at the end
        assertArrayEquals(shortArrayOf(1, 2, 3), DecodedPcm.shorts(b, 2, 6, AudioFormat.ENCODING_PCM_16BIT).all())
        b.position(4).limit(6)
        assertArrayEquals(shortArrayOf(1, 2, 3), DecodedPcm.shorts(b, 2, 6, AudioFormat.ENCODING_PCM_16BIT).all())
        assertEquals("left alone", 4 to 6, b.position() to b.limit())
    }

    @Test fun floatSamplesBecomeShorts() {
        val b = buffer(36) { for (v in listOf(7f, 0f, 0.5f, -0.5f, 1f, -1f, 2f, -2f, Float.NaN)) putFloat(v) }
        assertArrayEquals(shortArrayOf(0, 16384, -16384, 32767, -32768, 32767, -32768, 0), DecodedPcm.shorts(b, 4, 32, AudioFormat.ENCODING_PCM_FLOAT).all())
        val e = runCatching { DecodedPcm.shorts(b, 0, 36, AudioFormat.ENCODING_PCM_8BIT) }.exceptionOrNull()
        assertEquals(AudioPreparer.UNSUPPORTED, (e as EngineException).message)
    }

    @Test fun theLastFrameIsFilledWithSilence() {
        val sent = mutableListOf<Pair<Long, ShortArray>>()
        val f = OpusFrames { frame, start -> sent += start to frame.copyOf() }
        repeat(OpusFrames.SIZE + 3) { f.append(5) }
        assertEquals(1, sent.size)
        assertTrue(f.finish())
        assertEquals(listOf(0L, OpusFrames.SIZE.toLong()), sent.map { it.first })
        assertArrayEquals(ShortArray(OpusFrames.SIZE) { if (it < 3) 5 else 0 }, sent[1].second)
        assertEquals(2L * OpusFrames.SIZE, f.samples)
        assertEquals("without the filling", OpusFrames.SIZE + 3L, f.sound)
        val exact = OpusFrames { _, _ -> }.apply { repeat(OpusFrames.SIZE) { append(1) } }
        assertTrue(exact.finish())
        assertEquals(OpusFrames.SIZE.toLong(), exact.samples)
        assertFalse("no sound: nothing to stop", OpusFrames { _, _ -> error("sent") }.finish())
    }

    private fun prepare(open: () -> InputStream) = runCatching {
        runBlocking { AudioPreparer(tmp.root).withAudio(AudioSource("a.m4a", "audio/mp4", 3, open)) { error("sent") } }
    }.exceptionOrNull()!!

    @Test fun whyAConversionFailedIsKept() {
        val broken = prepare { throw IOException("read failed: /storage/a.m4a") }
        assertEquals("${AudioPreparer.FAILED} (IOException)", broken.message)
        assertTrue("$broken", broken is EngineException && broken.cause is IOException)
        assertEquals("no sound in it", AudioPreparer.EMPTY, prepare { "abc".byteInputStream() }.message)
        assertEquals("gone", prepare { throw FileNotFoundException("gone") }.message)
        assertTrue(prepare { throw FileNotFoundException("gone") } is FileNotFoundException)
        assertTrue(prepare { throw SecurityException("no") } is SecurityException)
        assertTrue(prepare { throw CancellationException("stop") } is CancellationException)
        assertEquals("no copy stays", emptyList<File>(), tmp.root.walk().filter { it.isFile }.toList())
    }
}
