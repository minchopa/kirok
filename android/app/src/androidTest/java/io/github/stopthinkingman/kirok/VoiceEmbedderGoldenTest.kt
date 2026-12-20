package io.github.stopthinkingman.kirok

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import io.github.stopthinkingman.kirok.voice.VoiceModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * The sherpa-onnx voice embedder against the Python reference vectors of `src/test/resources/voice` (synthetic
 * signal, no voice data; README there). These replaced the JVM ONNX Runtime tests when the embedder moved to sherpa.
 * Each candidate model is checked when it is on the device: `files/models/<id>.onnx` (voice fingerprint download),
 * or for CAM++ the identical file installed for on-device diarization. Run on the device without uninstalling:
 *   adb shell am instrument -w -e class io.github.stopthinkingman.kirok.VoiceEmbedderGoldenTest \
 *     io.github.stopthinkingman.kirok.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class VoiceEmbedderGoldenTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets

    @Test
    fun availableModelsMatchPythonEmbeddings() {
        val signal = syntheticSignal()
        var tested = 0
        for (spec in VoiceModels.candidates) {
            val golden = golden(spec.id) ?: continue
            val model = listOf(
                File(File(context.filesDir, "models"), "${spec.id}.onnx"),
                File(context.filesDir, "stt-models/campplus-zh-cn-16k-common/${spec.fileName}"),
            ).firstOrNull { it.isFile } ?: continue
            VoiceEmbedder.open(model.toPath()).use { embedder ->
                assertEquals(golden.size, embedder.dim)
                val c = cosine(embedder.embedSamples(signal), golden)
                println("VoiceEmbedderGoldenTest|${spec.id}|dim=${golden.size}|cos=${"%.6f".format(c)}")
                assertTrue("${spec.id} cosine $c < 0.999", c >= 0.999)
            }
            tested++
        }
        assumeTrue("no voice model on the device", tested > 0)
    }

    private fun syntheticSignal(): FloatArray {
        val bytes = testAssets.open("voice/fbank_golden.bin").use { it.readBytes() }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val n = b.getInt(0)
        return FloatArray(n) { b.getFloat(12 + 4 * it) }
    }

    private fun golden(id: String): FloatArray? {
        val bytes = runCatching { testAssets.open("voice/embedding_$id.f32").use { it.readBytes() } }.getOrNull() ?: return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val dim = b.getInt(0)
        return FloatArray(dim) { b.getFloat(4 + 4 * it) }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var d = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return d / sqrt(na * nb)
    }
}
