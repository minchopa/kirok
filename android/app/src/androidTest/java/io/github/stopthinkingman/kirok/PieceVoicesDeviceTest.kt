package io.github.stopthinkingman.kirok

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Which recordings the speakers of the pieces can be matched for: every file in `files/e2e/formats`, named `yes-…` or `no-…`.
 * One the Rust core does not handle is turned down at once, without a sample and without the decoder of the platform.
 */
@RunWith(AndroidJUnit4::class)
class PieceVoicesDeviceTest {
    @Test fun aFormatWithoutAFastDecoderIsTurnedDownAtOnce() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val files = File(inst.targetContext.filesDir, "e2e/formats").listFiles().orEmpty().sortedBy { it.name }
        assumeTrue("no files", files.isNotEmpty())
        val wrong = files.filter { f ->
            var samples = 0L
            AudioStreamDecoder.lastKind = "none"
            val t = System.nanoTime()
            val done = AudioStreamDecoder(inst.targetContext).decodeFast("file://${f.absolutePath}") { samples += it.size }
            val ms = (System.nanoTime() - t) / 1_000_000
            inst.sendStatus(0, Bundle().apply { putString("stream", "\nFORMAT|${f.name}|fast=$done|samples=$samples|ms=$ms|${AudioStreamDecoder.lastKind}\n") })
            assertTrue("${f.name}: never the platform's", AudioStreamDecoder.lastKind != "mediacodec")
            if (!done) assertTrue("${f.name}: $ms ms, $samples samples", samples == 0L && ms < 2_000)
            done != f.name.startsWith("yes-")
        }
        assertEquals("as expected", emptyList<File>(), wrong)
    }
}
