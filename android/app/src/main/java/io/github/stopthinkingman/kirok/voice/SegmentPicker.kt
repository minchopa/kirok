package io.github.stopthinkingman.kirok.voice

/**
 * Pure segment selector for voice fingerprinting (VOICE_FINGERPRINT_PLAN §2).
 *
 * 1. Per-speaker utterances of 3 s or longer, trimmed 300 ms at both ends.
 * 2. Exclude utterances overlapping another speaker or within 200 ms of another speaker's boundary.
 * 3. Longest first, max 5 per speaker, max 10 s per utterance (centered), max 40 s total per speaker.
 * 4. Speakers with less than 6 s total are reported as "too short".
 */
object SegmentPicker {
    const val MIN_UTTERANCE_MS = 3_000L
    const val TRIM_MS = 300L
    const val MIN_GAP_MS = 200L
    const val MAX_PER_SPEAKER = 5
    const val MAX_SEGMENT_MS = 10_000L
    const val MAX_SPEECH_PER_SPEAKER_MS = 40_000L
    const val MIN_SPEECH_MS = 6_000L

    data class Utterance(val speaker: String?, val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = endMs - startMs
    }

    data class TimeSpan(val speaker: String, val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = endMs - startMs
    }

    data class SpeakerSegments(val speaker: String, val spans: List<TimeSpan>, val totalMs: Long)

    data class Outcome(val picked: List<SpeakerSegments>, val tooShort: List<String>)

    fun pick(utterances: List<Utterance>): Outcome {
        val all = utterances.filter { !it.speaker.isNullOrBlank() && it.endMs > it.startMs }
        val order = LinkedHashMap<String, MutableList<TimeSpan>>()
        for (u in all) {
            val speaker = u.speaker!!
            if (u.durationMs < MIN_UTTERANCE_MS) continue
            val blocked = all.any { other ->
                other.speaker != null && other.speaker != speaker &&
                    other.startMs < u.endMs + MIN_GAP_MS && other.endMs > u.startMs - MIN_GAP_MS
            }
            if (blocked) continue
            val trimmedStart = u.startMs + TRIM_MS
            val trimmedEnd = u.endMs - TRIM_MS
            if (trimmedEnd <= trimmedStart) continue
            val len = minOf(trimmedEnd - trimmedStart, MAX_SEGMENT_MS)
            val center = (trimmedStart + trimmedEnd) / 2
            val start = center - len / 2
            order.getOrPut(speaker) { mutableListOf() } += TimeSpan(speaker, start, start + len)
        }
        val picked = mutableListOf<SpeakerSegments>()
        val tooShort = mutableListOf<String>()
        for ((speaker, candidates) in order) {
            val sorted = candidates.sortedWith(compareByDescending<TimeSpan> { it.durationMs }.thenBy { it.startMs })
            val spans = mutableListOf<TimeSpan>()
            var total = 0L
            for (seg in sorted) {
                if (spans.size >= MAX_PER_SPEAKER || total >= MAX_SPEECH_PER_SPEAKER_MS) break
                val remaining = MAX_SPEECH_PER_SPEAKER_MS - total
                val len = minOf(seg.durationMs, remaining)
                if (len < 1_000L) break
                val center = (seg.startMs + seg.endMs) / 2
                val start = center - len / 2
                spans += TimeSpan(speaker, start, start + len)
                total += len
            }
            if (total >= MIN_SPEECH_MS && spans.isNotEmpty()) {
                picked += SpeakerSegments(speaker, spans, total)
            } else {
                tooShort += speaker
            }
        }
        return Outcome(picked, tooShort)
    }
}
