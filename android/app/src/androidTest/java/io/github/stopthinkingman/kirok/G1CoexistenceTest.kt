package io.github.stopthinkingman.kirok

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Gate G1 (LOCAL_STT_SUBSCRIPTION_PLAN §6 M0-2): voice embedding, SenseVoice and diarization in one process.
 * Originally sherpa-onnx next to onnxruntime-android 1.32.0; since the embedder moved to sherpa (docs/perf, K5)
 * everything runs on the static-link AAR. Models are pushed outside the repo to the app's external files dir:
 *   files/g1/campplus.onnx, files/g1/sensevoice/{model.int8.onnx,tokens.txt}, files/g1/ko.wav
 */
@RunWith(AndroidJUnit4::class)
class G1CoexistenceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root: File = File(context.filesDir, "g1")
    private val campplus = File(root, "campplus.onnx")
    private val svDir = File(root, "sensevoice")
    private val svModel = File(svDir, "model.int8.onnx")
    private val svTokens = File(svDir, "tokens.txt")
    private val wav = File(root, "ko.wav")

    private fun requireModels() {
        val missing = listOf(campplus, svModel, svTokens, wav).filter { !it.isFile }
        assumeTrue("G1 models not pushed: root=$root missing=$missing", missing.isEmpty())
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            na += x * x
            nb += y * y
        }
        return if (na == 0.0 || nb == 0.0) 0.0 else dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))
    }

    private fun readWav16kMono(file: File): FloatArray {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            if (id == "fmt ") {
                channels = buf.getShort(pos + 10).toInt()
                sampleRate = buf.getInt(pos + 12)
                bits = buf.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataStart = pos + 8
                dataLen = minOf(size, bytes.size - dataStart)
                break
            }
            pos += 8 + size + (size and 1)
        }
        check(sampleRate == 16000 && channels == 1 && bits == 16) {
            "expected 16 kHz mono 16-bit wav, got $sampleRate Hz, $channels ch, $bits bit"
        }
        val frames = dataLen / 2
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            out[i] = buf.getShort(dataStart + i * 2) / 32768f
        }
        return out
    }

    private fun embed(path: File, samples: FloatArray): FloatArray =
        VoiceEmbedder.open(path.toPath()).use { it.embedSamples(samples) }

    private fun recognize(samples: FloatArray): String {
        val config = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply {
                sampleRate = 16000
                featureDim = 80
                dither = 0.0f
            }
            modelConfig = OfflineModelConfig().apply {
                senseVoice = OfflineSenseVoiceModelConfig().apply {
                    model = svModel.absolutePath
                    language = "ko"
                    useInverseTextNormalization = true
                }
                tokens = svTokens.absolutePath
                numThreads = 2
                debug = false
                provider = "cpu"
                modelType = "sense_voice"
            }
            decodingMethod = "greedy_search"
        }
        val recognizer = OfflineRecognizer(assetManager = null, config = config)
        try {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, 16000)
                recognizer.decode(stream)
                return recognizer.getResult(stream).text
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }
    }

    @Test
    fun embedThenSenseVoiceThenEmbedMatchesStandalone() {
        requireModels()
        val samples = readWav16kMono(wav)

        val standaloneEmbed = embed(campplus, samples)
        val standaloneText = recognize(samples)
        println("G1 standalone text=<$standaloneText> dim=${standaloneEmbed.size}")
        assertTrue("standalone embedding is empty", standaloneEmbed.size >= 192)
        assertTrue("standalone SenseVoice text is empty", standaloneText.isNotBlank())

        // Continuous sequence in one process: embed -> transcribe (with ORT 1.32 still loaded) -> embed again.
        VoiceEmbedder.open(campplus.toPath()).use { embedder ->
            val first = embedder.embedSamples(samples)
            val text = recognize(samples)
            val second = embedder.embedSamples(samples)
            val cosStandalone = cosine(first, standaloneEmbed)
            val cosSecond = cosine(second, standaloneEmbed)
            val cosFirstSecond = cosine(first, second)
            println("G1 cos(standalone,first)=$cosStandalone cos(standalone,second)=$cosSecond cos(first,second)=$cosFirstSecond")
            println("G1 interleaved text=<$text>")
            assertTrue("standalone vs interleaved cosine=$cosStandalone", cosStandalone >= 0.999)
            assertTrue("second embed cosine=$cosSecond", cosSecond >= 0.999)
            assertTrue("first vs second cosine=$cosFirstSecond", cosFirstSecond >= 0.999)
            assertEquals("SenseVoice text differs after embedding", standaloneText, text)
        }
    }

    @Test
    fun campplusLoadsInSherpaDiarization() {
        requireModels()
        val samples = readWav16kMono(wav)
        val config = OfflineSpeakerDiarizationConfig().apply {
            segmentation = OfflineSpeakerSegmentationModelConfig().apply {
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig().apply {
                    model = File(root, "pyannote/model.int8.onnx").absolutePath
                }
                numThreads = 1
                debug = false
                provider = "cpu"
            }
            embedding = SpeakerEmbeddingExtractorConfig(campplus.absolutePath, 1, false, "cpu")
            clustering = FastClusteringConfig().apply {
                numClusters = -1
                threshold = 0.5f
            }
            minDurationOn = 0.3f
            minDurationOff = 0.5f
        }
        val diarizer = OfflineSpeakerDiarization(assetManager = null, config = config)
        try {
            assertEquals(16000, diarizer.sampleRate())
            val segments = diarizer.process(samples)
            println("G1 diarization segments=${segments.size} " + segments.joinToString { "${it.start}-${it.end}:${it.speaker}" })
            assertTrue("diarization returned no segments", segments.isNotEmpty())
        } finally {
            diarizer.release()
        }
    }
}
