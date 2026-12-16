package io.github.stopthinkingman.kirok.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path

/**
 * ONNX Runtime speaker embedder with Kaldi fbank front-end.
 *
 * Tensor names, embedding dimension, sample rate, sample normalization and feature normalization
 * are read from the model's custom metadata (set by sherpa-onnx / 3D-Speaker exports), so nothing
 * about a specific model is hardcoded here.
 */
class VoiceEmbedder private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    val inputName: String,
    val outputName: String,
    val dim: Int,
    val sampleRate: Int,
    val normalizeSamples: Boolean,
    val featureNormalizeType: String,
) : AutoCloseable {

    /** Raw speaker embedding for precomputed [frames][80] fbank features. */
    fun embedFeatures(features: Array<FloatArray>): FloatArray {
        require(features.isNotEmpty()) { "no fbank frames" }
        val bins = features[0].size
        require(bins == Fbank.NUM_BINS) { "expected ${Fbank.NUM_BINS} mel bins, got $bins" }
        val flat = FloatArray(features.size * bins)
        for (f in features.indices) {
            require(features[f].size == bins) { "inconsistent frame size at $f" }
            System.arraycopy(features[f], 0, flat, f * bins, bins)
        }
        val shape = longArrayOf(1, features.size.toLong(), bins.toLong())
        val input = OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), shape)
        try {
            val result = session.run(mapOf(inputName to input))
            try {
                val tensor = result.get(0) as OnnxTensor
                val buffer = tensor.floatBuffer
                val out = FloatArray(buffer.remaining())
                buffer.get(out)
                require(out.size == dim) { "expected embedding dim $dim, got ${out.size}" }
                return out
            } finally {
                result.close()
            }
        } finally {
            input.close()
        }
    }

    /** Embed 16 kHz mono PCM samples in [-1, 1]. */
    fun embedSamples(samples: FloatArray, sampleRate: Int = Fbank.SAMPLE_RATE): FloatArray {
        require(sampleRate == this.sampleRate) {
            "model expects ${this.sampleRate} Hz audio, got $sampleRate Hz"
        }
        require(samples.isNotEmpty()) { "empty audio" }
        val scaled = if (normalizeSamples) {
            samples
        } else {
            FloatArray(samples.size) { samples[it] * 32768f }
        }
        var features = Fbank.compute(scaled)
        if (featureNormalizeType.isNotEmpty()) {
            if (featureNormalizeType != "global-mean") {
                throw IllegalStateException("unsupported feature_normalize_type: $featureNormalizeType")
            }
            features = Fbank.applyCmn(features)
        }
        return embedFeatures(features)
    }

    override fun close() {
        session.close()
    }

    companion object {
        const val DEFAULT_THREADS = 2

        fun open(modelPath: Path, threads: Int = DEFAULT_THREADS): VoiceEmbedder {
            require(Files.isRegularFile(modelPath)) { "model file not found: $modelPath" }
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions()
            val session: OrtSession
            try {
                options.setIntraOpNumThreads(threads)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                session = env.createSession(modelPath.toString(), options)
            } finally {
                options.close()
            }
            try {
                val inputName = session.inputNames.firstOrNull()
                    ?: error("model has no inputs: $modelPath")
                val outputName = session.outputNames.firstOrNull()
                    ?: error("model has no outputs: $modelPath")
                val meta = session.metadata.customMetadata ?: emptyMap()
                val dim = meta["output_dim"]?.toIntOrNull()
                    ?: error("model metadata has no output_dim: $modelPath")
                val sampleRate = meta["sample_rate"]?.toIntOrNull() ?: Fbank.SAMPLE_RATE
                val normalizeSamples = meta["normalize_samples"]?.let {
                    it != "0" && !it.equals("false", ignoreCase = true)
                } ?: true
                val featureNormalizeType = meta["feature_normalize_type"].orEmpty()
                return VoiceEmbedder(
                    env = env,
                    session = session,
                    inputName = inputName,
                    outputName = outputName,
                    dim = dim,
                    sampleRate = sampleRate,
                    normalizeSamples = normalizeSamples,
                    featureNormalizeType = featureNormalizeType,
                )
            } catch (t: Throwable) {
                session.close()
                throw t
            }
        }
    }
}
