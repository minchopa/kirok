package io.github.stopthinkingman.kirok.data.summaries

import io.github.stopthinkingman.kirok.data.db.SpeakerAliasEntity

/**
 * Speaker label precedence (VOICE_FINGERPRINT_PLAN §2):
 * user alias > voice fingerprint auto-confirm > AI context label > voice candidate suggestion.
 */
object VoiceLabelPolicy {
    const val ORIGIN_USER = "user"
    const val ORIGIN_VOICE = "voice"
    const val ORIGIN_AI = "ai"

    data class Candidate(val profileId: Long, val profileName: String)

    /** Result of applying one accepted AI label. */
    data class Decision(
        val origin: String,
        val profileId: Long?,
        val name: String,
        val promote: Boolean,
    )

    /** Aliases that AI must not overwrite and that are excluded from AI speaker_ids. */
    fun locked(rows: List<SpeakerAliasEntity>): Map<String, String> =
        rows.filter { (it.origin == ORIGIN_USER || it.origin == ORIGIN_VOICE) && it.alias.isNotBlank() }
            .associate { it.speaker to it.alias }

    fun isLocked(rows: List<SpeakerAliasEntity>, speaker: String): Boolean =
        rows.any { it.speaker == speaker && (it.origin == ORIGIN_USER || it.origin == ORIGIN_VOICE) && it.alias.isNotBlank() }

    /**
     * AI named a speaker with high confidence: if a voice candidate for that speaker carries the same profile
     * name, promote it to origin='voice' (and speaker_voice decision auto); otherwise save the AI name.
     */
    fun decide(aiName: String, candidate: Candidate?): Decision {
        val name = aiName.trim()
        if (candidate != null && name == candidate.profileName.trim()) {
            return Decision(ORIGIN_VOICE, candidate.profileId, candidate.profileName.trim(), true)
        }
        return Decision(ORIGIN_AI, null, name, false)
    }
}
