package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportStage
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.util.PerfLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/** Separation of a finished PCM spool into speakers, for on-device transcription and for [PostDiarizer]. */
internal object DiarizeStep {
    /**
     * One heavy audio job at a time in this process: two would not fit the heap and would starve each other. Taken
     * around a whole on-device transcription or one post separation, never inside another holder (it is not reentrant).
     */
    val HEAVY = Mutex()

    /**
     * The sample array is sized from the file and allocated once, after checking the heap that is free now. Running
     * out of memory is a skip reason, never a failed transcript. [process] is the native call; it cannot be interrupted.
     */
    fun run(
        spool: PcmSpool, key: String, words: List<TranscriptWord>, rt: Runtime = Runtime.getRuntime(),
        process: (FloatArray) -> List<DiarizationRules.Segment>?,
    ): DiarOutcome {
        fun skipped(skip: DiarizationRules.Skip) = DiarOutcome.Skipped(skip, DiarizationRules.note(skip, rt.maxMemory()))
        val samples = spool.samples(key)
        if (samples <= 0) return skipped(DiarizationRules.Skip.NO_SPEAKERS)
        rt.gc()
        val need = DiarizationRules.floatBytes(samples) + DiarizationRules.HEAP_HEADROOM_BYTES
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        PerfLog.mark("diar_info", "samples=$samples|needMB=${need shr 20}|freeHeapMB=${free shr 20}|maxHeapMB=${rt.maxMemory() shr 20}")
        if (samples > Int.MAX_VALUE || need + DiarizationRules.APP_HEAP_BYTES > rt.maxMemory()) return skipped(DiarizationRules.Skip.TOO_LONG)
        if (need > free) return skipped(DiarizationRules.Skip.NO_MEMORY)
        return try {
            val audio = FloatArray(samples.toInt())
            spool.readInto(key, audio)
            val raw = ErrorReporter.during(ReportStage.DIARIZE) { process(audio) } ?: run {
                ErrorReporter.report(ReportDomain.DIARIZE, ReportCode.FAILED)
                return skipped(DiarizationRules.Skip.FAILED)
            }
            val assigned = if (raw.isEmpty()) words else DiarizationRules.assignSpeakers(words, raw)
            if (assigned.any { it.speaker != null }) DiarOutcome.Assigned(assigned)
            else skipped(DiarizationRules.Skip.NO_SPEAKERS)
        } catch (e: OutOfMemoryError) {
            PerfLog.mark("diar_error", "OutOfMemoryError: ${e.message}")
            skipped(DiarizationRules.Skip.NO_MEMORY)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PerfLog.mark("diar_error", "${e.javaClass.simpleName}: ${e.message}")
            ErrorReporter.report(ReportDomain.DIARIZE, ReportCode.FAILED, throwable = e)
            skipped(DiarizationRules.Skip.FAILED)
        }
    }

    /** Decodes a recording into a complete spool; once more with MediaCodec when the Rust core breaks off. Returns the samples. */
    suspend fun fill(spool: PcmSpool, key: String, decode: suspend (mediaCodecOnly: Boolean, PcmSpool.Writer) -> Unit): Long {
        suspend fun once(mediaCodecOnly: Boolean): Long {
            val writer = spool.open(key)
            ErrorReporter.during(ReportStage.AUDIO_DECODE) { writer.use { w -> decode(mediaCodecOnly, w); w.finish() } }
            return writer.samples
        }
        return try {
            once(false)
        } catch (e: RustDecodeException) {
            PerfLog.mark("decoder_retry", "job=$key|phase=spool|reason=${e.message}")
            spool.delete(key)
            once(true)
        }
    }
}
