package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportStage
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.nio.file.Files
import java.nio.file.Path

/**
 * Speaker embedder on sherpa-onnx's [SpeakerEmbeddingExtractor] (Kaldi fbank front-end, model metadata such as
 * sample normalization and feature normalization read by sherpa).
 *
 * It replaced the ONNX Runtime + Kotlin fbank pipeline: on the CAM++ model both gave the same embedding (cosine
 * 1.000000 at 6 decimals on the synthetic test signal, 14 FLEURS clips and 13 test-device recordings,
 * docs/perf/RESULTS.md), so stored voice profiles stay valid. Dropping onnxruntime-android removes its native
 * library (sherpa links ONNX Runtime statically).
 *
 * Model files come from [VoiceModelManager], which pins their SHA-256, so the extractor only loads verified files.
 */
class VoiceEmbedder private constructor(
    private val extractor: SpeakerEmbeddingExtractor,
    val dim: Int,
) : AutoCloseable {
    val sampleRate: Int = SAMPLE_RATE

    /** Embed 16 kHz mono PCM samples in [-1, 1]. Throws [IllegalArgumentException] when the audio is too short. */
    fun embedSamples(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): FloatArray {
        require(sampleRate == this.sampleRate) { "model expects ${this.sampleRate} Hz audio, got $sampleRate Hz" }
        require(samples.isNotEmpty()) { "empty audio" }
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            require(extractor.isReady(stream)) { "audio too short for an embedding (${samples.size} samples)" }
            val out = ErrorReporter.during(ReportStage.VOICE_EMBED) { extractor.compute(stream) }
            require(out.size == dim) { "expected embedding dim $dim, got ${out.size}" }
            return out
        } finally {
            stream.release()
        }
    }

    override fun close() {
        extractor.release()
    }

    companion object {
        const val DEFAULT_THREADS = 2
        const val SAMPLE_RATE = 16_000

        fun open(modelPath: Path, threads: Int = DEFAULT_THREADS): VoiceEmbedder {
            require(Files.isRegularFile(modelPath)) { "model file not found: $modelPath" }
            val extractor = SpeakerEmbeddingExtractor(
                null, SpeakerEmbeddingExtractorConfig(modelPath.toString(), threads, false, "cpu"),
            )
            val dim = extractor.dim()
            if (dim <= 0) {
                extractor.release()
                error("model reports no embedding dimension: $modelPath")
            }
            return VoiceEmbedder(extractor, dim)
        }
    }
}
