package io.github.stopthinkingman.kirok.voice

import kotlin.math.sqrt

object VoiceMath {
    fun l2Normalize(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vector) sum += v.toDouble() * v.toDouble()
        val norm = sqrt(sum)
        if (norm == 0.0) return vector.copyOf()
        return FloatArray(vector.size) { (vector[it] / norm).toFloat() }
    }

    fun cosine(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size) { "dimension mismatch: ${a.size} vs ${b.size}" }
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            na += x * x
            nb += y * y
        }
        if (na == 0.0 || nb == 0.0) return 0.0
        return dot / (sqrt(na) * sqrt(nb))
    }

    /** Mean pairwise cosine of segment embeddings (consistency check). */
    fun meanPairwiseCosine(vectors: List<FloatArray>): Double {
        if (vectors.size < 2) return 1.0
        val normalized = vectors.map(::l2Normalize)
        var sum = 0.0
        var count = 0
        for (i in normalized.indices) {
            for (j in i + 1 until normalized.size) {
                sum += cosine(normalized[i], normalized[j])
                count++
            }
        }
        return if (count == 0) 1.0 else sum / count
    }

    /** Element-wise mean, re-normalized: the representative vector of a speaker in one recording. */
    fun meanNormalized(vectors: List<FloatArray>): FloatArray {
        require(vectors.isNotEmpty()) { "no vectors" }
        val dim = vectors[0].size
        val sum = DoubleArray(dim)
        for (v in vectors) {
            require(v.size == dim)
            for (i in 0 until dim) sum[i] += v[i]
        }
        val out = FloatArray(dim) { (sum[it] / vectors.size).toFloat() }
        return l2Normalize(out)
    }
}

/** Initial thresholds (VOICE_FINGERPRINT_PLAN §2), managed per model id and channel. */
data class VoiceThresholds(
    val autoMin: Double,
    val autoMargin: Double,
    val candidateMin: Double,
) {
    companion object {
        const val CHANNEL_MIC = "mic"
        const val CHANNEL_CALL = "call"
        const val CONSISTENCY_MIN = 0.50

        private val MIC = VoiceThresholds(autoMin = 0.60, autoMargin = 0.10, candidateMin = 0.45)
        private val CALL = VoiceThresholds(autoMin = 0.65, autoMargin = 0.10, candidateMin = 0.50)

        /** Per-model overrides after M0 measurements; empty = the plan defaults for every candidate. */
        private val OVERRIDES: Map<Pair<String, String>, VoiceThresholds> = emptyMap()

        fun forChannel(channel: String): VoiceThresholds =
            if (channel == CHANNEL_CALL) CALL else MIC

        fun forModel(modelId: String, channel: String): VoiceThresholds =
            OVERRIDES[modelId to channel] ?: forChannel(channel)
    }
}

object VoiceMatcher {
    const val DECISION_AUTO = "auto"
    const val DECISION_CANDIDATE = "candidate"
    const val DECISION_NONE = "none"
    const val DECISION_REJECTED = "rejected"
    const val DECISION_UNRELIABLE = "unreliable"

    data class Sample(val modelId: String, val channel: String, val vector: FloatArray)

    data class Profile(val id: Long, val name: String, val isSelf: Boolean = false, val samples: List<Sample>)

    data class ProfileScore(
        val profileId: Long,
        val profileName: String,
        val score: Double,
        val sameChannel: Boolean,
    )

    data class Match(
        val profileId: Long?,
        val profileName: String?,
        val score: Double?,
        val secondScore: Double?,
        val decision: String,
        val sameChannel: Boolean,
    )

    fun scoreProfiles(
        vector: FloatArray,
        modelId: String,
        channel: String,
        profiles: List<Profile>,
    ): List<ProfileScore> {
        val normalized = VoiceMath.l2Normalize(vector)
        return profiles.mapNotNull { profile ->
            val usable = profile.samples.filter { it.modelId == modelId }
            if (usable.isEmpty()) return@mapNotNull null
            val same = usable.filter { it.channel == channel }
            val other = usable.filter { it.channel != channel }
            val sameBest = same.maxOfOrNull { VoiceMath.cosine(normalized, it.vector) }
            val otherBest = other.maxOfOrNull { VoiceMath.cosine(normalized, it.vector) }
            if (sameBest != null && (otherBest == null || sameBest >= otherBest)) {
                ProfileScore(profile.id, profile.name, sameBest, true)
            } else if (otherBest != null) {
                ProfileScore(profile.id, profile.name, otherBest, false)
            } else {
                null
            }
        }.sortedWith(compareByDescending<ProfileScore> { it.score }.thenBy { it.profileId })
    }

    fun match(
        vector: FloatArray,
        modelId: String,
        channel: String,
        profiles: List<Profile>,
    ): Match {
        val scores = scoreProfiles(vector, modelId, channel, profiles)
        return decide(scores, modelId, channel)
    }

    fun decide(scores: List<ProfileScore>, modelId: String, channel: String): Match {
        if (scores.isEmpty()) return Match(null, null, null, null, DECISION_NONE, false)
        val top = scores[0]
        val second = scores.getOrNull(1)?.score
        val margin = top.score - (second ?: 0.0)
        val thresholds = VoiceThresholds.forModel(modelId, channel)
        if (top.sameChannel && top.score >= thresholds.autoMin && margin >= thresholds.autoMargin) {
            return Match(top.profileId, top.profileName, top.score, second, DECISION_AUTO, true)
        }
        if (top.score >= thresholds.candidateMin) {
            return Match(top.profileId, top.profileName, top.score, second, DECISION_CANDIDATE, top.sameChannel)
        }
        return Match(null, null, null, null, DECISION_NONE, top.sameChannel)
    }

    /**
     * One recording cannot auto-confirm the same profile for two speakers: the higher score keeps AUTO,
     * the other is demoted to CANDIDATE. Ties are broken by speaker key for determinism.
     */
    fun resolveRecording(matches: Map<String, Match>): Map<String, Match> {
        val result = matches.toMutableMap()
        val byProfile = result.filterValues { it.decision == DECISION_AUTO && it.profileId != null }
            .entries.groupBy { it.value.profileId!! }
        for ((_, group) in byProfile) {
            if (group.size < 2) continue
            val ordered = group.sortedWith(
                compareByDescending<Map.Entry<String, Match>> { it.value.score ?: 0.0 }.thenBy { it.key },
            )
            for (demote in ordered.drop(1)) {
                val m = demote.value
                result[demote.key] = m.copy(decision = DECISION_CANDIDATE)
            }
        }
        return result
    }
}
