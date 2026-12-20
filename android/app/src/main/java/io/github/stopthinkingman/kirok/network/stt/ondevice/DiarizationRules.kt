package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.model.TranscriptWord

/** Pure speaker-segment → word mapping for on-device diarization (JVM-tested). */
object DiarizationRules {
    /**
     * Measured on-device diarization cost with [DEFAULT_THREADS] (RTF 0.39 on the 60-minute sample, test tablet,
     * docs/perf/RESULTS.md K4; added to the ASR estimate).
     */
    const val ESTIMATED_RTF = 0.40

    fun estimatedMinutesPerHour(asrRtf: Double, diarize: Boolean): Int {
        val rtf = asrRtf + if (diarize) ESTIMATED_RTF else 0.0
        return kotlin.math.max(1, kotlin.math.round(rtf * 60.0).toInt())
    }

    /**
     * Expected wall time of one on-device job, shown before it starts: recognition at the model's RTF plus
     * diarization at [ESTIMATED_RTF] when it will run (on, and short enough for the heap).
     */
    fun estimateMinutes(durationMs: Long, asrRtf: Double, diarize: Boolean, maxHeap: Long): Int {
        val minutes = durationMs / 60_000.0
        val diar = diarize && minutes <= maxMinutes(maxHeap)
        return kotlin.math.max(1, kotlin.math.round(minutes * (asrRtf + if (diar) ESTIMATED_RTF else 0.0)).toInt())
    }

    fun diarizeExtraMinutesPerHour(): Int = kotlin.math.round(ESTIMATED_RTF * 60.0).toInt()

    /**
     * Threads for the segmentation and embedding models. K4 sweep on the 60-minute sample (docs/perf/RESULTS.md):
     * 1 thread 2136 s wall / 2049 s CPU, 2 threads 1420 s / 2790 s, 4 threads 1789 s / 6897 s (slower and 3.4x the
     * CPU: oversubscribed). 2 is the fastest and costs +36% CPU.
     */
    const val DEFAULT_THREADS = 2

    /** "Long recording" for the charge-only diarization option. */
    const val CHARGE_ONLY_MIN_MS = 30L * 60 * 1000

    fun waitForCharge(chargeOnlyLong: Boolean, durationMs: Long, charging: Boolean): Boolean =
        chargeOnlyLong && durationMs >= CHARGE_ONLY_MIN_MS && !charging

    data class Segment(val startMs: Long, val endMs: Long, val speakerId: Int)

    /** Why diarization did not run; [message] is stored on the transcript and shown on the detail screen. */
    enum class Skip(val message: String) {
        NO_MODEL("화자 분리 모델이 없어 화자 분리를 건너뛰었습니다"),
        TOO_LONG("녹음이 너무 길어 화자 분리를 건너뛰었습니다"),
        NO_MEMORY("메모리가 부족해 화자 분리를 건너뛰었습니다"),
        NO_SPACE("저장 공간이 부족해 화자 분리를 건너뛰었습니다"),
        NO_SPEAKERS("화자를 구분하지 못했습니다"),
        FAILED("화자 분리 중 오류가 나서 건너뛰었습니다"),
    }

    /** Diarization holds the whole recording as 16 kHz float samples in the Java heap. */
    fun floatBytes(samples: Long): Long = samples * 4

    fun samplesFor(durationMs: Long): Long = durationMs * 16

    /** Heap kept free beside the sample array (Kotlin objects, words, JNI). */
    const val HEAP_HEADROOM_BYTES = 48L * 1024 * 1024

    /** Typical heap of the running app itself; a recording that cannot fit beside it is "too long". */
    const val APP_HEAP_BYTES = 64L * 1024 * 1024

    /** Spool size plus a margin on the cache partition. */
    fun spoolBytes(samples: Long): Long = samples * 2

    const val DISK_HEADROOM_BYTES = 200L * 1024 * 1024

    /**
     * Decided before decoding: a recording whose sample array can never fit in this app's heap is too long;
     * one that fits the heap limit but not the heap that is free now is short of memory.
     */
    fun precheck(durationMs: Long, maxHeap: Long, usedHeap: Long, freeDisk: Long): Skip? {
        if (durationMs <= 0) return null
        val samples = samplesFor(durationMs)
        val need = floatBytes(samples) + HEAP_HEADROOM_BYTES
        return when {
            need + APP_HEAP_BYTES > maxHeap -> Skip.TOO_LONG
            need > maxHeap - usedHeap -> Skip.NO_MEMORY
            spoolBytes(samples) + DISK_HEADROOM_BYTES > freeDisk -> Skip.NO_SPACE
            else -> null
        }
    }

    /** Longest recording (minutes) whose samples fit a heap of [maxHeap] bytes. */
    fun maxMinutes(maxHeap: Long): Long = ((maxHeap - HEAP_HEADROOM_BYTES - APP_HEAP_BYTES).coerceAtLeast(0) / 4 / 16_000 / 60)

    /**
     * Assigns a normalized label (`speaker_1`, `speaker_2`, …) to each word by the largest time overlap
     * with a diarization segment; words without any overlap use the nearest segment by midpoint.
     */
    fun assignSpeakers(words: List<TranscriptWord>, rawSegments: List<Segment>): List<TranscriptWord> {
        if (words.isEmpty() || rawSegments.isEmpty()) return words
        val normalized = rawSegments.sortedBy { it.startMs }
        val ids = LinkedHashMap<Int, String>()
        for (seg in normalized) ids.getOrPut(seg.speakerId) { "speaker_${ids.size + 1}" }
        val labeled = normalized.map {
            Segment(it.startMs, it.endMs.coerceAtLeast(it.startMs + 1), 0) to ids.getValue(it.speakerId)
        }
        return words.map { word ->
            val wStart = word.startMs
            val wEnd = word.endMs.coerceAtLeast(wStart + 1)
            var bestOverlap = -1L
            var bestLabel: String? = null
            for ((seg, label) in labeled) {
                val overlap = minOf(wEnd, seg.endMs) - maxOf(wStart, seg.startMs)
                if (overlap > bestOverlap) {
                    bestOverlap = overlap
                    bestLabel = label
                }
            }
            if (bestOverlap > 0 && bestLabel != null) {
                word.copy(speaker = bestLabel)
            } else {
                val mid = (wStart + wEnd) / 2
                val nearest = labeled.minByOrNull { (seg, _) ->
                    val segMid = (seg.startMs + seg.endMs) / 2
                    kotlin.math.abs(mid - segMid)
                }?.second
                if (nearest != null) word.copy(speaker = nearest) else word
            }
        }
    }
}
