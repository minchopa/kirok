package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.AudioCopy
import io.github.stopthinkingman.kirok.network.stt.EngineException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** AudioPreparer's copy-to-cache step must stay bounded in both size and free space. */
class AudioPreparerTest {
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
}
