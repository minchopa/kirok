package io.github.stopthinkingman.kirok.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal object VoiceTestSupport {
    data class FbankGolden(
        val samples: FloatArray,
        val raw: Array<FloatArray>,
        val cmn: Array<FloatArray>,
        val frames: Int,
        val bins: Int,
    )

    fun syntheticSignal(n: Int = Fbank.SAMPLE_RATE): FloatArray {
        val out = FloatArray(n)
        var state = 12345L
        for (i in 0 until n) {
            state = (state * 1664525L + 1013904223L) and 0xFFFFFFFFL
            val noise = ((state / 4294967296.0) - 0.5) * 0.08
            val t = i.toDouble() / Fbank.SAMPLE_RATE
            val envelope = 0.6 + 0.4 * sin(2.0 * PI * 3.0 * t)
            val clean = envelope * (
                0.25 * sin(2.0 * PI * 220.0 * t) +
                    0.12 * sin(2.0 * PI * 660.0 * t + 0.5) +
                    0.08 * sin(2.0 * PI * 1320.0 * t + 1.1)
                )
            out[i] = (clean + noise).toFloat()
        }
        return out
    }

    fun loadFbankGolden(): FbankGolden {
        val stream = checkNotNull(javaClass.getResourceAsStream("/voice/fbank_golden.bin")) {
            "missing test resource /voice/fbank_golden.bin"
        }
        val bytes = stream.use { it.readBytes() }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val numSamples = buffer.int
        val numFrames = buffer.int
        val numBins = buffer.int
        val samples = FloatArray(numSamples) { buffer.float }
        val raw = Array(numFrames) { FloatArray(numBins) { buffer.float } }
        val cmn = Array(numFrames) { FloatArray(numBins) { buffer.float } }
        return FbankGolden(samples, raw, cmn, numFrames, numBins)
    }

    fun loadEmbeddingGolden(modelId: String): FloatArray? {
        val stream = javaClass.getResourceAsStream("/voice/embedding_$modelId.f32") ?: return null
        val bytes = stream.use { it.readBytes() }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val dim = buffer.int
        return FloatArray(dim) { buffer.float }
    }

    fun findModelPath(spec: VoiceModelSpec): Path? {
        val dirs = listOfNotNull(
            System.getenv("KIROK_VOICE_MODEL_DIR")?.let { Paths.get(it) },
            System.getProperty("kirok.voice.model.dir")?.let { Paths.get(it) },
            Paths.get("/tmp/kirok-models"),
            Paths.get("build/voice-models"),
        )
        for (dir in dirs) {
            val candidate = dir.resolve(spec.fileName)
            if (Files.isRegularFile(candidate)) return candidate
        }
        val explicit = System.getenv("KIROK_VOICE_MODEL_PATH")
            ?: System.getProperty("kirok.voice.model.path")
        if (explicit != null) {
            val candidate = Paths.get(explicit)
            if (Files.isRegularFile(candidate) &&
                (candidate.fileName.toString() == spec.fileName || spec.id == VoiceModels.DEFAULT_ID)
            ) {
                return candidate
            }
        }
        return null
    }

    fun cosine(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size) { "size mismatch: ${a.size} vs ${b.size}" }
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            normA += x * x
            normB += y * y
        }
        if (normA == 0.0 || normB == 0.0) return 0.0
        return dot / (kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB))
    }

    fun maxAbsDiff(a: Array<FloatArray>, b: Array<FloatArray>): Double {
        require(a.size == b.size) { "frame mismatch: ${a.size} vs ${b.size}" }
        var worst = 0.0
        for (f in a.indices) {
            require(a[f].size == b[f].size)
            for (i in a[f].indices) {
                val diff = abs(a[f][i].toDouble() - b[f][i].toDouble())
                if (diff > worst) worst = diff
            }
        }
        return worst
    }

    fun maxAbsDiff(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size)
        var worst = 0.0
        for (i in a.indices) {
            val diff = abs(a[i].toDouble() - b[i].toDouble())
            if (diff > worst) worst = diff
        }
        return worst
    }
}
