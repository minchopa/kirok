package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.data.model.TranscriptWord

/** Pure speaker-segment → word mapping for on-device diarization (JVM-tested). */
object DiarizationRules {
    /** Measured on-device diarization cost (RTF ≈ 0.45, SenseVoice sample; added to the ASR estimate). */
    const val ESTIMATED_RTF = 0.45

    fun estimatedMinutesPerHour(asrRtf: Double, diarize: Boolean): Int {
        val rtf = asrRtf + if (diarize) ESTIMATED_RTF else 0.0
        return kotlin.math.max(1, kotlin.math.round(rtf * 60.0).toInt())
    }

    fun diarizeExtraMinutesPerHour(): Int = kotlin.math.round(ESTIMATED_RTF * 60.0).toInt()

    data class Segment(val startMs: Long, val endMs: Long, val speakerId: Int)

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
