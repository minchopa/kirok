package io.github.stopthinkingman.kirok.voice

/**
 * When an automatic match is sure enough to be stored as another sample of the profile. Stricter than the match itself
 * and measured against samples the user confirmed only, so that automatic samples never vouch for each other.
 *
 * Microphone recordings only. For calls no limit was found that keeps other people out (band-limited voices are all
 * alike), so a call adds a sample only when the user confirms the name. [MIC_MIN] was measured on public Korean speech
 * (48 people, VOICE_FINGERPRINT_PLAN.md), not yet on real recordings.
 */
object VoiceAutoLearn {
    const val MAX_PER_PROFILE = 3
    const val MIC_MIN = 0.90
    /** Kept for measurements only: [passes] never gets that far for a call. */
    const val CALL_MIN = 0.80
    const val MARGIN = 0.15
    const val CONSISTENCY_MIN = 0.60
    const val MIN_SPEECH_MS = 10_000L
    /** One segment always agrees with itself (consistency 1.0), so a mixed voice would pass unnoticed. */
    const val MIN_SEGMENTS = 2

    /**
     * [score]: best confirmed sample of the same channel. [runnerUp]: best confirmed sample of anyone else, any channel.
     * [segments]: how many segments [consistency] was really computed from.
     */
    fun passes(channel: String, score: Double, runnerUp: Double, consistency: Double, speechMs: Long, segments: Int): Boolean {
        if (channel != VoiceThresholds.CHANNEL_MIC) return false
        return score >= MIC_MIN && score - runnerUp >= MARGIN && consistency >= CONSISTENCY_MIN && speechMs >= MIN_SPEECH_MS &&
            segments >= MIN_SEGMENTS
    }

    /** [confirmed]: every profile with its user samples only. */
    fun eligible(
        vector: FloatArray, modelId: String, channel: String, speechMs: Long, consistency: Double, segments: Int,
        profileId: Long, confirmed: List<VoiceMatcher.Profile>,
    ): Boolean {
        fun best(p: VoiceMatcher.Profile, any: Boolean) = p.samples
            .filter { it.modelId == modelId && it.vector.size == vector.size && (any || it.channel == channel) }
            .maxOfOrNull { VoiceMath.cosine(vector, it.vector) }
        val score = confirmed.firstOrNull { it.id == profileId }?.let { best(it, any = false) } ?: return false
        val runnerUp = confirmed.filter { it.id != profileId }.mapNotNull { best(it, any = true) }.maxOrNull() ?: 0.0
        return passes(channel, score, runnerUp, consistency, speechMs, segments)
    }
}
