package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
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
import io.github.stopthinkingman.kirok.network.stt.WaitForChargeException
import io.github.stopthinkingman.kirok.util.PerfLog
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
    private val diarizeThreads: Int = DiarizationRules.DEFAULT_THREADS,
    private val diarizeChargeOnlyLong: Boolean = false,
    private val isCharging: () -> Boolean = { true },
) : TranscribeEngine {
    override val id = SttEngineId.ON_DEVICE
    private val baseModelId: String = models.catalog.resolveModelId(selectedModelId, flavor)
    private var actualModelId: String = baseModelId
    override val modelWire: String get() = "ondevice:$actualModelId"

    private val store: SttCheckpointStore by lazy { SttCheckpointStore(File(context.filesDir, "stt-jobs")) }
    private val spool: PcmSpool by lazy { PcmSpool(File(context.cacheDir, "stt-pcm")) }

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

    /** "약 N분 예상" for the status line before a job starts; null without a model RTF. */
    fun estimateNote(durationMs: Long): String? {
        val rtf = models.catalog.model(baseModelId)?.estimatedRtf ?: return null
        if (durationMs <= 0) return null
        val min = DiarizationRules.estimateMinutes(durationMs, rtf, diarizeEnabled, Runtime.getRuntime().maxMemory())
        return "이 폰에서 처리 중 · 약 ${min}분 예상" + if (diarizeEnabled) " (화자 분리 포함)" else ""
    }

    override suspend fun deleteRemote(remoteRef: String) {
        store.delete(remoteRef.removePrefix("dev:"))
        spool.delete(remoteRef.removePrefix("dev:"))
    }

    private suspend fun runJob(jobId: String, modelId: String, uri: String?, checkpoint: SttCheckpoint): Transcript {
        val spec = models.catalog.model(modelId)
            ?: throw EngineException("이 폰의 전사 모델을 찾을 수 없습니다.")
        if (uri.isNullOrBlank()) throw EngineException("오디오 파일을 열 수 없습니다.")
        if (!models.beginUse(modelId)) throw EngineException("이 폰에 전사 모델을 내려받아 주세요")
        var cp = checkpoint
        PerfLog.mark("job_start", "job=$jobId|resumeFromMs=${checkpoint.processedUntilMs}|passComplete=${checkpoint.passComplete}")
        val spool = this.spool
        var keepSpool = false
        try {
            spool.sweepExcept(jobId) { store.exists(it) }
            // Diarization plan, decided before any decoding: a skip reason, or a PCM spool written during the pass.
            val diarModels = if (cp.diarizeEnabled && cp.diarizeNote == null) OnDeviceDiarizer.from(models) else null
            if (cp.diarizeEnabled && cp.diarizeNote == null) {
                val skip = if (diarModels == null) DiarizationRules.Skip.NO_MODEL else {
                    val rt = Runtime.getRuntime()
                    AudioStreamDecoder(context).durationMs(uri)?.let {
                        DiarizationRules.precheck(it, rt.maxMemory(), rt.totalMemory() - rt.freeMemory(), spool.usableSpace())
                    }
                }
                if (skip != null) {
                    cp.diarizeNote = noteFor(skip)
                    store.saveState(cp)
                    PerfLog.mark("diar_skip", "reason=$skip|at=precheck")
                }
            }
            val wantSpool = cp.diarizeEnabled && cp.diarizeNote == null
            if (!cp.passComplete) {
                cp = try {
                    transcriptionPass(jobId, spec, modelId, uri, cp, if (wantSpool) spool.open(jobId) else null, false)
                } catch (e: RustDecodeException) {
                    // The Rust core failed mid-stream: start over once with MediaCodec. Segments recognized from
                    // the Rust samples and the partial spool are dropped so the whole result comes from one decoder.
                    Log.w(TAG, "job $jobId: ${e.message}; transcribing again with MediaCodec")
                    PerfLog.mark("decoder_retry", "job=$jobId|reason=${e.message}")
                    val fresh = restartCheckpoint(cp)
                    spool.delete(jobId)
                    transcriptionPass(jobId, spec, modelId, uri, fresh, if (wantSpool) spool.open(jobId) else null, true)
                }
            }
            if (wantSpool && cp.words.isNotEmpty() && diarizeChargeOnlyLong) {
                val durationMs = if (spool.isComplete(jobId)) spool.samples(jobId) / 16 else AudioStreamDecoder(context).durationMs(uri) ?: 0L
                if (DiarizationRules.waitForCharge(true, durationMs, isCharging())) {
                    // Checkpoint (passComplete) and the finished spool stay; the worker resumes here while charging.
                    keepSpool = true
                    PerfLog.mark("diar_wait_charge")
                    throw WaitForChargeException()
                }
            }
            if (cp.passComplete && wantSpool && cp.words.isNotEmpty() && !spool.isComplete(jobId)) {
                // Resumed after the pass (stopped during diarization): rebuild only the spool, no recognition.
                suspend fun rebuild(mediaCodecOnly: Boolean): Long {
                    val writer = spool.open(jobId)
                    writer.use { w ->
                        AudioStreamDecoder(context).decode(uri, CHUNK_SAMPLES, mediaCodecOnly) { w.write(it) }
                        w.finish()
                    }
                    return writer.samples
                }
                val samples = try {
                    rebuild(false)
                } catch (e: RustDecodeException) {
                    Log.w(TAG, "job $jobId: ${e.message}; rebuilding the PCM spool with MediaCodec")
                    PerfLog.mark("decoder_retry", "job=$jobId|phase=spool|reason=${e.message}")
                    spool.delete(jobId)
                    rebuild(true)
                }
                PerfLog.mark("pcm", "rebuilt=$samples")
            }
            if (wantSpool && cp.words.isNotEmpty()) {
                PerfLog.mark("diar_start")
                when (val r = runDiarization(jobId, cp.words, cp.diarizeSpeakers, diarModels!!)) {
                    is DiarOutcome.Assigned -> { cp.replaceWords(r.words); cp.diarized = true }
                    is DiarOutcome.Skipped -> cp.diarizeNote = noteFor(r.skip)
                }
                PerfLog.mark("diar_end", "diarized=${cp.diarized}|note=${cp.diarizeNote}")
                if (cp.diarizeNote != null) store.saveState(cp)
            }
            val ckptFile = store.sizeOf(jobId)
            store.delete(jobId)
            PerfLog.mark("job_end", "diarized=${cp.diarized}|words=${cp.words.size}|ckptBytes=${store.bytesWritten}|ckptFile=$ckptFile|" +
                "textSha=${PerfLog.sha(cp.text)}|timingSha=${PerfLog.sha(cp.words.joinToString(",") { "${it.startMs}-${it.endMs}" })}")
            return Transcript(
                text = cp.text.trim(),
                words = cp.words,
                diarized = cp.diarized,
                engine = "ondevice:$modelId",
                usageMicros = 0L,
                diarizeNote = cp.diarizeNote,
            )
        } catch (e: CancellationException) {
            // Checkpoint is kept on disk: resume starts at the next VAD segment.
            PerfLog.mark("job_cancel")
            throw e
        } catch (e: EngineException) {
            PerfLog.mark("job_fail", "EngineException: ${e.message}")
            throw e
        } catch (e: AudioDecodeException) {
            PerfLog.mark("job_fail", "AudioDecodeException: ${e.message}")
            throw EngineException("오디오를 읽을 수 없습니다. 파일 형식을 확인해 주세요.", retryable = false)
        } catch (e: Exception) {
            PerfLog.mark("job_fail", "${e.javaClass.simpleName}: ${e.message}")
            throw EngineException("이 폰에서 전사하지 못했습니다: ${e.message ?: e.javaClass.simpleName}", retryable = true)
        } finally {
            // The spool never outlives a run: a resume rewrites it (during the pass, or alone after it).
            if (!keepSpool) spool.delete(jobId)
            models.endUse(modelId)
        }
    }

    /** A new, empty checkpoint for the same job (same settings and diarization note), written over the old one. */
    private fun restartCheckpoint(old: SttCheckpoint): SttCheckpoint {
        val fresh = SttCheckpoint(
            jobId = old.jobId, modelId = old.modelId,
            diarizeEnabled = old.diarizeEnabled, diarizeSpeakers = old.diarizeSpeakers, diarizeNote = old.diarizeNote,
        )
        store.save(fresh)
        return fresh
    }

    /** VAD + recognition over the whole recording; recognized segments are checkpointed, earlier ones skipped. */
    private suspend fun transcriptionPass(
        jobId: String,
        spec: SttModelSpec,
        modelId: String,
        uri: String,
        checkpoint: SttCheckpoint,
        pcm: PcmSpool.Writer?,
        mediaCodecOnly: Boolean,
    ): SttCheckpoint {
        val cp = checkpoint
        val supportVad = models.catalog.support("silero-vad")
            ?: throw EngineException("음성 구간 감지 모델 정보를 찾을 수 없습니다.")
        val vadPath = File(models.modelDir(supportVad.id), supportVad.files["model"] ?: "silero_vad.onnx")
        if (!vadPath.isFile) throw EngineException("음성 구간 감지 모델을 먼저 내려받아 주세요")
        val specCap = spec.maxSegmentMs.coerceIn(1_000, 60_000)
        val specMin = spec.minSegmentMs.coerceIn(0, 5_000)
        pcm.use {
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
                        store.appendSegment(cp, segEndMs, text, words)
                    }
                }

                AudioStreamDecoder(context).decode(uri, CHUNK_SAMPLES, mediaCodecOnly) { chunk ->
                    pcm?.write(chunk)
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
            pcm?.finish()
        }
        cp.passComplete = true
        store.saveState(cp)
        PerfLog.mark("transcribe_end", "words=${cp.words.size}|pcmSamples=${pcm?.samples}")
        return cp
    }

    private fun noteFor(skip: DiarizationRules.Skip): String = when (skip) {
        DiarizationRules.Skip.TOO_LONG ->
            "${skip.message} (이 폰은 약 ${DiarizationRules.maxMinutes(Runtime.getRuntime().maxMemory())}분까지)"
        else -> skip.message
    }

    private sealed interface DiarOutcome {
        class Assigned(val words: List<TranscriptWord>) : DiarOutcome
        class Skipped(val skip: DiarizationRules.Skip) : DiarOutcome
    }

    /**
     * Diarizes the job's PCM spool: the sample array is sized from the file and allocated once, after checking
     * the heap that is free now. Running out of memory is a skip reason, never a failed transcript.
     */
    private fun runDiarization(jobId: String, words: List<TranscriptWord>, speakerCount: Int, m: OnDeviceDiarizer): DiarOutcome {
        val samples = spool.samples(jobId)
        if (samples <= 0) return DiarOutcome.Skipped(DiarizationRules.Skip.NO_SPEAKERS)
        val rt = Runtime.getRuntime()
        rt.gc()
        val need = DiarizationRules.floatBytes(samples) + DiarizationRules.HEAP_HEADROOM_BYTES
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        PerfLog.mark("diar_info", "samples=$samples|needMB=${need shr 20}|freeHeapMB=${free shr 20}|maxHeapMB=${rt.maxMemory() shr 20}")
        if (samples > Int.MAX_VALUE || need + DiarizationRules.APP_HEAP_BYTES > rt.maxMemory()) return DiarOutcome.Skipped(DiarizationRules.Skip.TOO_LONG)
        if (need > free) return DiarOutcome.Skipped(DiarizationRules.Skip.NO_MEMORY)
        return try {
            val audio = FloatArray(samples.toInt())
            spool.readInto(jobId, audio)
            val raw = m.process(audio, speakerCount, diarizeThreads) ?: return DiarOutcome.Skipped(DiarizationRules.Skip.FAILED)
            val assigned = if (raw.isEmpty()) words else DiarizationRules.assignSpeakers(words, raw)
            if (assigned.any { it.speaker != null }) DiarOutcome.Assigned(assigned)
            else DiarOutcome.Skipped(DiarizationRules.Skip.NO_SPEAKERS)
        } catch (e: OutOfMemoryError) {
            PerfLog.mark("diar_error", "OutOfMemoryError: ${e.message}")
            DiarOutcome.Skipped(DiarizationRules.Skip.NO_MEMORY)
        } catch (e: Exception) {
            PerfLog.mark("diar_error", "${e.javaClass.simpleName}: ${e.message}")
            DiarOutcome.Skipped(DiarizationRules.Skip.FAILED)
        }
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
        /**
         * 100 ms decoder chunks for VAD. 500 ms chunks changed sherpa VAD segmentation on the 60-minute sample
         * (3933 instead of 5087 words, docs/perf/RESULTS.md K3), so the chunk size stays; the decoder no longer copies.
         */
        private const val TAG = "KirokOnDevice"
        private const val CHUNK_SAMPLES = 1600
        private const val ONLINE_CHUNK = 3200
        private const val THREADS = 2
    }
}
