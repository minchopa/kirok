package io.github.stopthinkingman.kirok

import android.media.MediaMetadataRetriever
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.stt.AudioPreparer
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** The conversion for MAI with the codecs of a device. `files/e2e/long.m4a` is a made-up recording; nothing is sent. */
@RunWith(AndroidJUnit4::class)
class AudioPreparerDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val dir = File(context.cacheDir, "preparer-test").apply { deleteRecursively(); mkdirs() }
    private val preparer = AudioPreparer(dir)
    private val made = File(context.cacheDir, "preparer-made").apply { deleteRecursively(); mkdirs() }

    /** The copies of a conversion; they have a folder of their own in there. */
    private fun left() = dir.walk().filter { it.isFile }.toList()

    @After fun clean() { dir.deleteRecursively(); made.deleteRecursively() }

    private fun source(f: File, mime: String) = AudioSource(f.name, mime, f.length(), open = { f.inputStream() })
    private fun report(line: String) = inst.sendStatus(0, Bundle().apply { putString("stream", "\nPREPARER|$line\n") })

    /** Seconds of 16 kHz sound and its loudness, minute by minute. */
    private suspend fun heard(f: File): Pair<Double, List<Double>> {
        var n = 0L
        val squares = mutableListOf<Double>()
        AudioStreamDecoder(context).decode("file://${f.absolutePath}", 1600, true) { chunk ->
            for (v in chunk) {
                val minute = (n++ / (60 * 16_000)).toInt()
                if (minute == squares.size) squares += 0.0
                squares[minute] += v.toDouble() * v
            }
        }
        return n / 16_000.0 to squares.map { sqrt(it / (60 * 16_000)) }
    }

    private suspend fun converted(f: File, mime: String, check: suspend (File, AudioSource) -> Unit) = preparer.withAudio(source(f, mime)) { a ->
        val out = File(made, "out.ogg").also { o -> a.open().use { i -> o.outputStream().use(i::copyTo) } }
        assertEquals("audio/ogg", a.mimeType)
        assertPositions(out)
        check(out, a)
    }

    /**
     * The pages themselves, read here and not with the app's own code: a player, the app's decoder and ffmpeg all read over the
     * wrong positions that MAI refuses. The encoder of Android 16 QPR2 and later has to be tried, the ones before cannot show it.
     * Returns the length in samples at 48 kHz.
     */
    private fun assertPositions(f: File): Long {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var at = 0
        var n = 0
        var samples = 0L
        var last = 0L
        var flags = 0
        while (at < b.capacity()) {
            assertEquals("page $n", 0x5367674F, b.getInt(at)) // OggS
            assertTrue("page $n follows the end", flags and 4 == 0)
            flags = b.get(at + 5).toInt()
            last = b.getLong(at + 6)
            assertEquals(n, b.getInt(at + 18))
            val lacing = List(b.get(at + 26).toInt() and 0xFF) { b.get(at + 27 + it).toInt() and 0xFF }
            // Each packet is one frame of 20 ms, which is what Android's encoder makes.
            if (n >= 2) samples += lacing.count { it < 255 } * 960
            if (n >= 2 && flags and 4 == 0) assertEquals("the end of page $n is where its packets end", samples, last)
            at += 27 + lacing.size + lacing.sum()
            n++
        }
        assertEquals("the last page says so", 4, flags)
        assertTrue("$last $samples", last in samples - 959..samples)
        return last - (b.getShort(28 + 10).toInt() and 0xFFFF)
    }

    /** Down to a file whose first page with sound is its last. */
    @Test fun shortSoundsKeepEverySample() = runBlocking {
        for (n in listOf(3, 300, 2_400, 14_400, 43_200, 48_000, 240_009)) {
            val f = wav("n$n.wav", 1, 16, ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(n) { putShort((9_000 * sin(2 * Math.PI * 440 * it / 48_000)).toInt().toShort()) } }.array())
            converted(f, "audio/x-short") { out, _ -> assertEquals("$n", n / 3 * 3L, assertPositions(out)) }
        }
    }

    @Test fun aLongRecordingKeepsItsLengthAndSound() = runBlocking {
        val long = File(context.filesDir, "e2e/long.m4a")
        assumeTrue("no recording", long.isFile)
        val t0 = System.nanoTime()
        converted(long, "audio/mp4") { out, a ->
            val took = (System.nanoTime() - t0) / 1_000_000_000
            val (before, loud) = heard(long)
            val (after, still) = heard(out)
            val stated = MediaMetadataRetriever().use { it.setDataSource(out.path); it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() / 1000.0 }
            val far = loud.indices.filter { it < still.size && loud[it] > 0.005 && abs(still[it] / loud[it] - 1) > 0.25 }
            report("before_s=%.2f|after_s=%.2f|stated_s=%.2f|error=%.4f%%|bytes=%d|took_s=%d|minutes=%d|far=%s".format(before, after, stated, abs(after - before) / before * 100, a.sizeBytes, took, loud.size, far))
            assertTrue("$before s", before >= 45 * 60)
            assertTrue("$before $after", abs(after - before) <= before * 0.01)
            assertTrue("$before $stated", abs(stated - before) <= before * 0.01)
            assertEquals("minutes that sound different", emptyList<Int>(), far)
        }
        assertEquals("nothing left behind", 0, left().size)
    }

    private fun wav(name: String, format: Int, bits: Int, data: ByteArray): File = File(made, name).apply {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(format.toShort()).putShort(1)
            .putInt(48_000).putInt(48_000 * bits / 8).putShort((bits / 8).toShort()).putShort(bits.toShort()).put("data".toByteArray()).putInt(data.size)
        writeBytes(h.array() + data)
    }

    @Test fun floatSamplesSoundTheSame() = runBlocking {
        val n = 48_000 * 5 + 7
        fun tone(i: Int) = 0.4 * sin(2 * Math.PI * 440 * i / 48_000)
        val float = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(n) { putFloat(tone(it).toFloat()) } }.array()
        val short = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(n) { putShort((tone(it) * 32767).toInt().toShort()) } }.array()
        val levels = mutableListOf<Double>()
        // "audio/x-float" is not on the list of what is sent as it is, so both are converted.
        for (f in listOf(wav("float.wav", 3, 32, float), wav("short.wav", 1, 16, short))) converted(f, "audio/x-float") { out, _ ->
            val (seconds, loud) = heard(out)
            report("${f.name}|seconds=%.3f|level=%.5f".format(seconds, loud[0]))
            assertTrue("$seconds", abs(seconds - 5.0) < 0.05)
            levels += loud[0]
        }
        assertTrue("$levels", levels[0] > 0.01 && abs(levels[0] / levels[1] - 1) < 0.05)
    }

    @Test fun aRecordingWithoutSoundIsAReadableError() = runBlocking {
        for (f in listOf(wav("empty.wav", 1, 16, ByteArray(0)), File(made, "zero.m4a").apply { writeBytes(ByteArray(0)) }, File(made, "text.m4a").apply { writeText("not audio") })) {
            val e = runCatching { preparer.withAudio(source(f, "audio/mp4")) { error("sent") } }.exceptionOrNull()
            report("${f.name}|$e")
            assertTrue("$e", e is EngineException && e.message!!.contains("주세요"))
            assertEquals(0, left().size)
        }
    }

    @Test fun stoppingIsNotAnError() = runBlocking {
        val long = File(context.filesDir, "e2e/long.m4a")
        assumeTrue("no recording", long.isFile)
        val run = async(Dispatchers.IO) { runCatching { preparer.withAudio(source(long, "audio/mp4")) { error("sent") } }.exceptionOrNull() }
        while (left().none { it.name.endsWith(".ogg") && it.length() > 0 }) delay(50)
        run.cancel()
        run.join()
        val e = runCatching { run.await() }.fold({ it }, { it })
        report("cancelled|${e?.javaClass?.simpleName}")
        assertTrue("$e", e is CancellationException)
        assertEquals(0, left().size)
    }
}
