package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.network.stt.TranscribeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.UUID

/**
 * On-device transcription via sherpa-onnx. Audio is decoded in streaming chunks to 16 kHz mono, segmented by
 * Silero VAD, and each segment is recognized and checkpointed to `filesDir/stt-jobs/<jobId>.json`; a stopped
 * worker or force-stopped app resumes from the last completed segment without re-recognizing earlier ones.
 */
class OnDeviceEngine(
    private val context: Context,
    private val models: SttModelManager,
    private val selectedModelId: String,
    private val flavor: String,
    private val diarizeEnabled: Boolean = true,
    private val diarizeSpeakers: Int = 0,
) : TranscribeEngine {
    override val id = SttEngineId.ON_DEVICE
    private val baseModelId: String = models.catalog.resolveModelId(selectedModelId, flavor)
    private var actualModelId: String = baseModelId
    override val modelWire: String get() = "ondevice:$actualModelId"

    private val store: SttCheckpointStore by lazy { SttCheckpointStore(File(context.filesDir, "stt-jobs")) }

    override fun notReadyReason(s: AppSettings): String? = when {
        !models.isReady(baseModelId) -> "이 폰에 전사 모델을 내려받아 주세요"
        else -> null
    }

    override suspend fun transcribe(
        audio: AudioSource,
        options: TranscriptionOptions,
        listener: TranscribeListener,
    ): Transcript {
        val spec = models.catalog.model(baseModelId)
            ?: throw EngineException("이 폰의 전사 모델을 찾을 수 없습니다. 설정에서 모델을 다시 골라 주세요.")
        if (!models.isReady(baseModelId)) throw EngineException("이 폰에 전사 모델을 내려받아 주세요")
        val jobId = UUID.randomUUID().toString()
        actualModelId = spec.id
        val initial = SttCheckpoint(
            jobId = jobId, modelId = spec.id,
            diarizeEnabled = diarizeEnabled, diarizeSpeakers = diarizeSpeakers.coerceIn(0, 6),
        )
        store.save(initial)
        listener.onInteractionCreated("dev:$jobId")
        return runJob(jobId, spec.id, audio.uri, initial)
    }

    override suspend fun resume(
        jobRef: String,
        remoteRef: String?,
        listener: TranscribeListener,
        audio: AudioSource?,
    ): Transcript {
        val jobId = jobRef.removePrefix("dev:")
        val cp = store.load(jobId)
        val modelId = cp?.modelId?.takeIf { models.catalog.model(it) != null } ?: baseModelId
        actualModelId = modelId
        if (!models.isReady(modelId)) throw EngineException("이 폰에 전사 모델을 내려받아 주세요")
        val initial = cp ?: SttCheckpoint(
            jobId = jobId, modelId = modelId,
            diarizeEnabled = diarizeEnabled, diarizeSpeakers = diarizeSpeakers.coerceIn(0, 6),
        )
        return runJob(jobId, modelId, audio?.uri, initial)
    }

    override suspend fun deleteRemote(remoteRef: String) {
        store.delete(remoteRef.removePrefix("dev:"))
    }

    private suspend fun runJob(jobId: String, modelId: String, uri: String?, checkpoint: SttCheckpoint): Transcript {
        val spec = models.catalog.model(modelId)
            ?: throw EngineException("이 폰의 전사 모델을 찾을 수 없습니다.")
        val supportVad = models.catalog.support("silero-vad")
            ?: throw EngineException("음성 구간 감지 모델 정보를 찾을 수 없습니다.")
        if (uri.isNullOrBlank()) throw EngineException("오디오 파일을 열 수 없습니다.")
        if (!models.beginUse(modelId)) throw EngineException("이 폰에 전사 모델을 내려받아 주세요")
        var cp = checkpoint
        try {
            val vadPath = File(models.modelDir(supportVad.id), supportVad.files["model"] ?: "silero_vad.onnx")
            if (!vadPath.isFile) throw EngineException("음성 구간 감지 모델을 먼저 내려받아 주세요")
            val specCap = spec.maxSegmentMs.coerceIn(1_000, 60_000)
            val specMin = spec.minSegmentMs.coerceIn(0, 5_000)
            val recognizer = createRecognizer(spec, modelId)
            val vad = createVad(vadPath, specCap)
            try {
                val store = this.store
                fun handleSegment() {
                    val seg = vad.front()
                    vad.pop()
                    val startSample = seg.start.coerceAtLeast(0L)
                    for (piece in VadSegmentPolicy.split(startSample, seg.samples, SAMPLE_RATE, specCap)) {
                        val segStartMs = piece.startSample * 1000L / SAMPLE_RATE
                        val segEndMs = (piece.startSample + piece.samples.size) * 1000L / SAMPLE_RATE
                        if (segEndMs <= cp.processedUntilMs) continue
                        val prepared = VadSegmentPolicy.padToMin(piece.samples, SAMPLE_RATE, specMin)
                        val result = recognizer.transcribe(prepared)
                        val words = wordsFrom(result, segStartMs, segEndMs)
                        val text = if (words.isNotEmpty()) words.joinToString(" ") { it.text }.trim() else result.text.trim()
                        cp = cp.append(segEndMs, text, words)
                        store.save(cp)
                    }
                }

                val decoder = AudioStreamDecoder(context)
                decoder.decode(uri, CHUNK_SAMPLES) { chunk ->
                    vad.acceptWaveform(chunk)
                    while (!vad.empty()) handleSegment()
                }
                vad.flush()
                while (!vad.empty()) handleSegment()
                currentCoroutineContext().ensureActive()
            } finally {
                runCatching { vad.release() }
                runCatching { recognizer.close() }
            }
            if (cp.diarizeEnabled && cp.words.isNotEmpty()) {
                val assigned = runCatching { runDiarization(uri, cp.words, cp.diarizeSpeakers) }.getOrNull()
                if (assigned != null && assigned.any { it.speaker != null }) {
                    cp = cp.copy(words = assigned, diarized = true)
                    store.save(cp)
                }
            }
            store.delete(jobId)
            return Transcript(
                text = cp.text.trim(),
                words = cp.words,
                diarized = cp.diarized,
                engine = "ondevice:$modelId",
                usageMicros = 0L,
            )
        } catch (e: CancellationException) {
            // Checkpoint is kept on disk: resume starts at the next VAD segment.
            throw e
        } catch (e: EngineException) {
            throw e
        } catch (e: AudioDecodeException) {
            throw EngineException("오디오를 읽을 수 없습니다. 파일 형식을 확인해 주세요.", retryable = false)
        } catch (e: Exception) {
            throw EngineException("이 폰에서 전사하지 못했습니다: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        } finally {
            models.endUse(modelId)
        }
    }

    private suspend fun runDiarization(uri: String, words: List<TranscriptWord>, speakerCount: Int): List<TranscriptWord>? {
        val pyan = models.catalog.support("pyannote-segmentation-3.0") ?: return null
        val camp = models.catalog.support("campplus-zh-cn-16k-common") ?: return null
        val pyanFile = File(models.supportDir(pyan.id), pyan.files["model"] ?: "model.int8.onnx")
        val campFile = File(models.supportDir(camp.id), camp.files["model"] ?: "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx")
        if (!pyanFile.isFile || !campFile.isFile) return null
        val audio = decodeAll(uri) ?: return null
        val config = OfflineSpeakerDiarizationConfig().apply {
            segmentation = OfflineSpeakerSegmentationModelConfig().apply {
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig().apply { model = pyanFile.absolutePath }
                numThreads = 1
                debug = false
                provider = "cpu"
            }
            embedding = SpeakerEmbeddingExtractorConfig(campFile.absolutePath, 1, false, "cpu")
            clustering = FastClusteringConfig().apply {
                numClusters = if (speakerCount in 2..6) speakerCount else -1
                threshold = 0.5f
            }
            minDurationOn = 0.3f
            minDurationOff = 0.5f
        }
        val diarizer = OfflineSpeakerDiarization(assetManager = null, config = config)
        try {
            if (diarizer.sampleRate() != SAMPLE_RATE) return null
            val segments = diarizer.process(audio)
            if (segments.isEmpty()) return null
            val raw = segments.map {
                DiarizationRules.Segment(
                    startMs = (it.start * 1000f).toLong().coerceAtLeast(0L),
                    endMs = (it.end * 1000f).toLong().coerceAtLeast(0L),
                    speakerId = it.speaker,
                )
            }
            return DiarizationRules.assignSpeakers(words, raw)
        } finally {
            diarizer.release()
        }
    }

    private suspend fun decodeAll(uri: String): FloatArray? {
        val chunks = ArrayList<FloatArray>()
        var total = 0
        AudioStreamDecoder(context).decode(uri, 16000) { chunk ->
            chunks.add(chunk)
            total += chunk.size
        }
        if (total == 0) return null
        val out = FloatArray(total)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        chunks.clear()
        return out
    }

    private data class LocalResult(
        val text: String,
        val tokens: List<String>,
        val timestamps: FloatArray,
    )

    private interface LocalRecognizer : AutoCloseable {
        fun transcribe(samples: FloatArray): LocalResult
    }

    private fun createRecognizer(spec: SttModelSpec, modelId: String): LocalRecognizer {
        val dir = models.modelDir(modelId)
        fun p(role: String): String = File(dir, spec.files[role] ?: error("model file role missing: $role")).absolutePath
        return when (spec.engineType) {
            "sense_voice" -> {
                val config = OfflineRecognizerConfig().apply {
                    featConfig = featureConfig()
                    modelConfig = OfflineModelConfig().apply {
                        senseVoice = OfflineSenseVoiceModelConfig().apply {
                            model = p("model")
                            language = "ko"
                            useInverseTextNormalization = true
                        }
                        tokens = p("tokens")
                        numThreads = THREADS
                        provider = "cpu"
                        modelType = "sense_voice"
                    }
                    decodingMethod = "greedy_search"
                }
                offlineRecognizer(config)
            }
            "whisper" -> {
                val config = OfflineRecognizerConfig().apply {
                    featConfig = featureConfig()
                    modelConfig = OfflineModelConfig().apply {
                        whisper = OfflineWhisperModelConfig().apply {
                            encoder = p("encoder")
                            decoder = p("decoder")
                            language = "ko"
                            task = "transcribe"
                            enableTokenTimestamps = true
                            enableSegmentTimestamps = true
                        }
                        tokens = p("tokens")
                        numThreads = THREADS
                        provider = "cpu"
                        modelType = "whisper"
                    }
                    decodingMethod = "greedy_search"
                }
                offlineRecognizer(config)
            }
            "nemo_transducer" -> {
                val config = OfflineRecognizerConfig().apply {
                    featConfig = featureConfig()
                    modelConfig = OfflineModelConfig().apply {
                        transducer = OfflineTransducerModelConfig().apply {
                            encoder = p("encoder")
                            decoder = p("decoder")
                            joiner = p("joiner")
                        }
                        tokens = p("tokens")
                        numThreads = THREADS
                        provider = "cpu"
                        modelType = "nemo_transducer"
                    }
                    decodingMethod = "greedy_search"
                }
                offlineRecognizer(config)
            }
            "nemotron_online" -> onlineRecognizer {
                val config = OnlineRecognizerConfig().apply {
                    featConfig = featureConfig()
                    modelConfig = OnlineModelConfig().apply {
                        transducer = OnlineTransducerModelConfig().apply {
                            encoder = p("encoder")
                            decoder = p("decoder")
                            joiner = p("joiner")
                        }
                        tokens = p("tokens")
                        numThreads = THREADS
                        provider = "cpu"
                    }
                    decodingMethod = "greedy_search"
                    enableEndpoint = false
                }
                OnlineRecognizer(assetManager = null, config = config)
            }
            else -> throw EngineException("지원하지 않는 온디바이스 엔진 형식입니다: ${spec.engineType}")
        }
    }

    private fun offlineRecognizer(config: OfflineRecognizerConfig): LocalRecognizer {
        val rec = OfflineRecognizer(assetManager = null, config = config)
        return object : LocalRecognizer {
            override fun transcribe(samples: FloatArray): LocalResult {
                val stream = rec.createStream()
                try {
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    rec.decode(stream)
                    val result = rec.getResult(stream)
                    return LocalResult(result.text, result.tokens.toList(), result.timestamps)
                } finally {
                    stream.release()
                }
            }
            override fun close() = rec.release()
        }
    }

    private fun onlineRecognizer(build: () -> OnlineRecognizer): LocalRecognizer {
        val rec = build()
        return object : LocalRecognizer {
            override fun transcribe(samples: FloatArray): LocalResult {
                val stream = rec.createStream()
                try {
                    stream.setOption("language", "ko")
                    var offset = 0
                    while (offset < samples.size) {
                        val end = minOf(offset + ONLINE_CHUNK, samples.size)
                        stream.acceptWaveform(samples.copyOfRange(offset, end), SAMPLE_RATE)
                        while (rec.isReady(stream)) rec.decode(stream)
                        offset = end
                    }
                    stream.inputFinished()
                    while (rec.isReady(stream)) rec.decode(stream)
                    val result = rec.getResult(stream)
                    return LocalResult(result.text, result.tokens.toList(), result.timestamps)
                } finally {
                    stream.release()
                }
            }
            override fun close() = rec.release()
        }
    }

    private fun featureConfig() = FeatureConfig().apply {
        sampleRate = SAMPLE_RATE
        featureDim = 80
        dither = 0f
    }

    private fun createVad(modelPath: File, maxSegmentMs: Int): Vad {
        val config = VadModelConfig().apply {
            sileroVadModelConfig = SileroVadModelConfig().apply {
                model = modelPath.absolutePath
                threshold = 0.5f
                minSilenceDuration = 0.5f
                minSpeechDuration = 0.25f
                windowSize = 512
                maxSpeechDuration = (maxSegmentMs / 1000f).coerceIn(1f, 28f)
            }
            sampleRate = SAMPLE_RATE
            numThreads = 1
            provider = "cpu"
            debug = false
        }
        return Vad(assetManager = null, config = config)
    }

    private data class Acc(val text: StringBuilder, val startSec: Float)

    private fun wordsFrom(result: LocalResult, segStartMs: Long, segEndMs: Long): List<TranscriptWord> {
        val cleanText = result.text.trim()
        if (cleanText.isEmpty() && result.tokens.all { it.isBlank() }) return emptyList()
        val tokens = result.tokens
        val times = result.timestamps
        if (tokens.isEmpty() || times.isEmpty() || times.size != tokens.size) {
            return if (cleanText.isEmpty()) emptyList() else listOf(TranscriptWord(cleanText, segStartMs, segEndMs))
        }
        val accs = ArrayList<Acc>()
        var current: Acc? = null
        for (i in tokens.indices) {
            val raw = tokens[i]
            if (raw.isEmpty()) continue
            if (raw.isBlank()) { current = null; continue }
            if (raw.startsWith("<|") && raw.endsWith("|>")) continue
            val leadSpace = raw.first().isWhitespace()
            val piece = raw.trim()
            if (piece.isEmpty()) { current = null; continue }
            if (current != null && !leadSpace && piece.first() in ".,!?;:)'\"%") {
                current.text.append(piece)
                continue
            }
            if (current == null || leadSpace) {
                val acc = Acc(StringBuilder(piece), times[i].coerceAtLeast(0f))
                accs.add(acc)
                current = acc
            } else {
                current.text.append(piece)
            }
        }
        if (accs.isEmpty()) {
            return if (cleanText.isEmpty()) emptyList() else listOf(TranscriptWord(cleanText, segStartMs, segEndMs))
        }
        val spanMs = (segEndMs - segStartMs).coerceAtLeast(1L)
        return accs.mapIndexed { i, acc ->
            val startRel = acc.startSec.coerceIn(0f, ((spanMs) / 1000f))
            val startMs = segStartMs + (startRel * 1000f).toLong().coerceIn(0L, spanMs)
            val nextStart = if (i + 1 < accs.size) {
                val ns = accs[i + 1].startSec.coerceIn(0f, (spanMs) / 1000f)
                segStartMs + (ns * 1000f).toLong().coerceIn(0L, spanMs)
            } else segEndMs
            var endMs = maxOf(nextStart, startMs + 20L).coerceAtMost(segEndMs)
            if (endMs <= startMs) endMs = minOf(segEndMs, startMs + 20L)
            TranscriptWord(acc.text.toString(), startMs, endMs.coerceAtLeast(startMs))
        }.filter { it.text.isNotBlank() }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600
        private const val ONLINE_CHUNK = 3200
        private const val THREADS = 2
    }
}
