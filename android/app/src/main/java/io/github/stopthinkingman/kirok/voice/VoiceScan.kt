package io.github.stopthinkingman.kirok.voice

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Computes the voices of a recording one speaker after the other and hands each one over at once. The time is asked
 * before every piece of sound: decoding does not stop in the middle, and what is there when the time is up counts.
 */
object VoiceScan {
    class Piece(val vector: FloatArray, val channel: String)
    class Voice(val vector: FloatArray, val channel: String, val speechMs: Long, val consistency: Double, val segments: Int)

    /** [piece] returns null when it cannot be used. False: the time was up before the last speaker. */
    suspend fun run(
        picked: List<SegmentPicker.SpeakerSegments>,
        inTime: () -> Boolean,
        piece: suspend (SegmentPicker.TimeSpan) -> Piece?,
        done: suspend (speaker: String, voice: Voice) -> Unit,
    ): Boolean {
        for (speaker in picked) {
            val vectors = mutableListOf<FloatArray>()
            var channel = VoiceThresholds.CHANNEL_MIC
            var usedMs = 0L
            var cut = false
            for (span in speaker.spans) {
                currentCoroutineContext().ensureActive()
                if (!inTime()) { cut = true; break }
                val p = piece(span) ?: continue
                channel = p.channel
                vectors += VoiceMath.l2Normalize(p.vector)
                usedMs += span.durationMs
            }
            // Cut off: as much speech as any other speaker needs, or nothing.
            if (vectors.isNotEmpty() && (!cut || usedMs >= SegmentPicker.MIN_SPEECH_MS)) {
                done(speaker.speaker, Voice(VoiceMath.meanNormalized(vectors), channel, usedMs, VoiceMath.meanPairwiseCosine(vectors), vectors.size))
            }
            if (cut) return false
        }
        return true
    }
}
