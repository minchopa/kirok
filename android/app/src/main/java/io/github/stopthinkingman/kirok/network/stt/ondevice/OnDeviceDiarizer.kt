package io.github.stopthinkingman.kirok.network.stt.ondevice

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.voice.VoiceEmbedder
import java.io.File

/** sherpa-onnx speaker diarization (pyannote segmentation + CAM++ embeddings + fast clustering), then [SpeakerRegroup]. */
class OnDeviceDiarizer(val segmentation: File, val embedding: File) {
    /**
     * Speaker segments of 16 kHz mono [audio]; null when the runtime expects another sample rate.
     * [threads] is used for both the segmentation and the embedding model.
     */
    fun process(audio: FloatArray, speakerCount: Int, threads: Int): List<DiarizationRules.Segment>? {
        val config = OfflineSpeakerDiarizationConfig().apply {
            segmentation = OfflineSpeakerSegmentationModelConfig().apply {
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig().apply { model = this@OnDeviceDiarizer.segmentation.absolutePath }
                numThreads = threads
                debug = false
                provider = "cpu"
            }
            embedding = SpeakerEmbeddingExtractorConfig(this@OnDeviceDiarizer.embedding.absolutePath, threads, false, "cpu")
            clustering = FastClusteringConfig().apply {
                numClusters = -1 // finely first; a number set by the user counts when the pieces are joined
                threshold = 0.5f
            }
            minDurationOn = 0.3f
            minDurationOff = 0.5f
        }
        val d = OfflineSpeakerDiarization(assetManager = null, config = config)
        val found = try {
            if (d.sampleRate() != 16_000) return null
            d.process(audio).map {
                DiarizationRules.Segment(
                    startMs = (it.start * 1000f).toLong().coerceAtLeast(0L),
                    endMs = (it.end * 1000f).toLong().coerceAtLeast(0L),
                    speakerId = it.speaker,
                )
            }
        } finally {
            d.release()
        }
        if (found.isEmpty()) return found
        return VoiceEmbedder.open(embedding.toPath(), threads).use { voices ->
            SpeakerRegroup.regroup(found, if (speakerCount in DiarizeJobs.PEOPLE) speakerCount else 0) { s ->
                val from = (s.startMs * 16).toInt().coerceIn(0, audio.size)
                val to = (minOf(s.endMs, s.startMs + MAX_EMBED_MS) * 16).toInt().coerceIn(from, audio.size)
                try {
                    voices.embedSamples(audio.copyOfRange(from, to))
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        }
    }

    companion object {
        /** Of one stretch of speech; more adds nothing to its voice and only costs memory. */
        private const val MAX_EMBED_MS = 30_000L

        /** The installed diarization models, or null when either is missing. */
        fun from(models: SttModelManager): OnDeviceDiarizer? {
            val pyan = models.catalog.support("pyannote-segmentation-3.0") ?: return null
            val camp = models.catalog.support("campplus-zh-cn-16k-common") ?: return null
            val pyanFile = File(models.supportDir(pyan.id), pyan.files["model"] ?: "model.int8.onnx")
            val campFile = File(models.supportDir(camp.id), camp.files["model"] ?: "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx")
            if (!pyanFile.isFile || !campFile.isFile) return null
            return OnDeviceDiarizer(pyanFile, campFile)
        }
    }
}
