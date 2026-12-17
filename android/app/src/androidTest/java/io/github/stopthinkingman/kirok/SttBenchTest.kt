package io.github.stopthinkingman.kirok

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * M0-4 on-device measurement harness (LOCAL_STT_SUBSCRIPTION_PLAN §6). Models and samples are pushed
 * outside the repository to files/g1 on the test device; when absent the tests are skipped.
 */
@RunWith(AndroidJUnit4::class)
class SttBenchTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root: File = File(context.filesDir, "g1")
    private val samplesDir = File(root, "samples")
    private val sampleNames = listOf("mic0", "mic1", "mic2", "mic3", "mic4", "call1", "call2", "call3", "long")

    private fun requireReady(vararg files: File) {
        val all = files.toList() + listOf(File(root, "campplus.onnx"))
        assumeTrue("bench files missing: ${all.filter { !it.isFile }}", all.all { it.isFile })
        assumeTrue("sample wavs missing", sampleNames.all { File(samplesDir, "$it.wav").isFile })
    }

    private fun readWav(file: File): FloatArray {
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
            "expected 16 kHz mono 16-bit, got $sampleRate Hz $channels ch $bits bit"
        }
        val frames = dataLen / 2
        return FloatArray(frames) { buf.getShort(dataStart + it * 2) / 32768f }
    }

    private fun peakRssKb(): String {
        val line = File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM:") } ?: return "?"
        return line.trim().split(Regex("\\s+")).getOrNull(1) ?: "?"
    }

    private fun tsInfo(timestamps: FloatArray?): String {
        if (timestamps == null || timestamps.isEmpty()) return "n=0"
        val first = timestamps.first()
        val last = timestamps.last()
        val sorted = timestamps.all { it >= 0f && it < 86400f }
        return "n=${timestamps.size},first=${"%.2f".format(first)},last=${"%.2f".format(last)},monotonic=${timestamps.toList().zipWithNext().all { (a, b) -> b >= a }},finite=$sorted"
    }

    private fun logLine(model: String, sample: String, durSec: Double, decodeMs: Long, text: String, ts: String, extra: String = "") {
        val rtf = if (durSec > 0) decodeMs / 1000.0 / durSec else 0.0
        val clean = text.replace('\n', ' ').replace('|', '/')
        println("BENCH|$model|$sample|dur_s=${"%.2f".format(durSec)}|decode_ms=$decodeMs|rtf=${"%.4f".format(rtf)}|ts=$ts|$extra|text=<$clean>")
    }

    private fun runOffline(model: String, config: OfflineRecognizerConfig) {
        val t0 = System.nanoTime()
        val recognizer = OfflineRecognizer(assetManager = null, config = config)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        println("BENCH|$model|load_ms=$loadMs|peak_kb=${peakRssKb()}")
        try {
            for (name in sampleNames) {
                val samples = readWav(File(samplesDir, "$name.wav"))
                val durSec = samples.size / 16000.0
                val start = System.nanoTime()
                val stream = recognizer.createStream()
                try {
                    stream.acceptWaveform(samples, 16000)
                    recognizer.decode(stream)
                    val result: OfflineRecognizerResult = recognizer.getResult(stream)
                    val ms = (System.nanoTime() - start) / 1_000_000
                    logLine(model, name, durSec, ms, result.text, tsInfo(result.timestamps), "tokens=${result.tokens.size},lang=${result.lang},durations=${result.durations.size},words=${result.words.size}")
                } finally {
                    stream.release()
                }
            }
        } finally {
            recognizer.release()
        }
        println("BENCH|$model|peak_end_kb=${peakRssKb()}")
    }

    private fun featureConfig() = FeatureConfig().apply {
        sampleRate = 16000
        featureDim = 80
        dither = 0.0f
    }

    @Test
    fun benchSenseVoice() {
        val dir = File(root, "sensevoice")
        val model = File(dir, "model.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        requireReady(model, tokens)
        val config = OfflineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OfflineModelConfig().apply {
                senseVoice = OfflineSenseVoiceModelConfig().apply {
                    this.model = model.absolutePath
                    language = "ko"
                    useInverseTextNormalization = true
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
                modelType = "sense_voice"
            }
            decodingMethod = "greedy_search"
        }
        runOffline("sensevoice", config)
    }

    @Test
    fun benchWhisperTiny() {
        val dir = File(root, "whisper-tiny")
        val enc = File(dir, "tiny-encoder.int8.onnx")
        val dec = File(dir, "tiny-decoder.int8.onnx")
        val tokens = File(dir, "tiny-tokens.txt")
        requireReady(enc, dec, tokens)
        val config = OfflineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OfflineModelConfig().apply {
                whisper = OfflineWhisperModelConfig().apply {
                    encoder = enc.absolutePath
                    decoder = dec.absolutePath
                    language = "ko"
                    task = "transcribe"
                    enableTokenTimestamps = true
                    enableSegmentTimestamps = true
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
                modelType = "whisper"
            }
            decodingMethod = "greedy_search"
        }
        runOffline("whisper-tiny", config)
    }

    @Test
    fun benchWhisperTurbo() {
        val dir = File(root, "whisper-turbo")
        val enc = File(dir, "turbo-encoder.int8.onnx")
        val dec = File(dir, "turbo-decoder.int8.onnx")
        val tokens = File(dir, "turbo-tokens.txt")
        requireReady(enc, dec, tokens)
        val config = OfflineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OfflineModelConfig().apply {
                whisper = OfflineWhisperModelConfig().apply {
                    encoder = enc.absolutePath
                    decoder = dec.absolutePath
                    language = "ko"
                    task = "transcribe"
                    enableTokenTimestamps = true
                    enableSegmentTimestamps = true
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
                modelType = "whisper"
            }
            decodingMethod = "greedy_search"
        }
        runOffline("whisper-turbo", config)
    }

    @Test
    fun benchParakeetV3() {
        val dir = File(root, "parakeet-v3")
        val enc = File(dir, "encoder.int8.onnx")
        val dec = File(dir, "decoder.int8.onnx")
        val joi = File(dir, "joiner.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        requireReady(enc, dec, joi, tokens)
        val config = OfflineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OfflineModelConfig().apply {
                transducer = OfflineTransducerModelConfig().apply {
                    encoder = enc.absolutePath
                    decoder = dec.absolutePath
                    joiner = joi.absolutePath
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
                modelType = "nemo_transducer"
            }
            decodingMethod = "greedy_search"
        }
        runOffline("parakeet-v3", config)
    }

    @Test
    fun benchCohereNano() {
        val dir = File(root, "cohere")
        val enc = File(dir, "cohere-encoder.int8.onnx")
        val dec = File(dir, "cohere-decoder.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        requireReady(enc, dec, tokens)
        val config = OfflineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OfflineModelConfig().apply {
                cohereTranscribe = OfflineCohereTranscribeModelConfig().apply {
                    encoder = enc.absolutePath
                    decoder = dec.absolutePath
                    language = "ko"
                    usePunct = true
                    useItn = true
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
                modelType = "cohere_transcribe"
            }
            decodingMethod = "greedy_search"
        }
        runOffline("cohere-nano", config)
    }

    @Test
    fun benchNemotronStreaming() {
        val dir = File(root, "nemotron")
        val enc = File(dir, "encoder.int8.onnx")
        val dec = File(dir, "decoder.int8.onnx")
        val joi = File(dir, "joiner.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        requireReady(enc, dec, joi, tokens)
        val config = OnlineRecognizerConfig().apply {
            featConfig = featureConfig()
            modelConfig = OnlineModelConfig().apply {
                transducer = OnlineTransducerModelConfig().apply {
                    encoder = enc.absolutePath
                    decoder = dec.absolutePath
                    joiner = joi.absolutePath
                }
                this.tokens = tokens.absolutePath
                numThreads = 2
                provider = "cpu"
            }
            decodingMethod = "greedy_search"
            enableEndpoint = false
        }
        val t0 = System.nanoTime()
        val recognizer = OnlineRecognizer(assetManager = null, config = config)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        println("BENCH|nemotron|load_ms=$loadMs|peak_kb=${peakRssKb()}")
        try {
            for (name in sampleNames) {
                val samples = readWav(File(samplesDir, "$name.wav"))
                val durSec = samples.size / 16000.0
                val start = System.nanoTime()
                val stream = recognizer.createStream()
                try {
                    stream.setOption("language", "ko")
                    val chunk = 3200
                    var offset = 0
                    while (offset < samples.size) {
                        val end = minOf(offset + chunk, samples.size)
                        stream.acceptWaveform(samples.copyOfRange(offset, end), 16000)
                        while (recognizer.isReady(stream)) recognizer.decode(stream)
                        offset = end
                    }
                    stream.inputFinished()
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val result = recognizer.getResult(stream)
                    val ms = (System.nanoTime() - start) / 1_000_000
                    logLine("nemotron", name, durSec, ms, result.text, tsInfo(result.timestamps), "tokens=${result.tokens.size}")
                } finally {
                    stream.release()
                }
            }
        } finally {
            recognizer.release()
        }
        println("BENCH|nemotron|peak_end_kb=${peakRssKb()}")
    }
}
