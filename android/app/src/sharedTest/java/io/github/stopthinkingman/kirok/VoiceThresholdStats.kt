package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.voice.VoiceAutoLearn
import io.github.stopthinkingman.kirok.voice.VoiceMath
import io.github.stopthinkingman.kirok.voice.VoiceMatcher

/**
 * How well the limits of [VoiceAutoLearn] separate people, measured on voices whose speaker the user has named.
 * Test code only: it is in no APK of the app. The report has counts and distributions and nothing else; people and
 * recordings are numbers that exist only while it runs.
 */
object VoiceThresholdStats {
    class Voice(val person: Int, val recording: Int, val modelId: String, val channel: String, val vector: FloatArray, val speechMs: Long, val consistency: Double)

    private class Scored(val voice: Voice, val own: Double?, val best: Double?, val runnerUp: Double, val bestIsOwn: Boolean, val stranger: Double?, val strangerRunnerUp: Double)

    private const val STEP = 0.05
    private val SCORES = (12..18).map { it * STEP }
    private val MARGINS = listOf(0.05, 0.10, 0.15, 0.20)

    /** Each voice is compared with the voices of all other recordings, as if those were the confirmed samples. */
    fun report(voices: List<Voice>): List<String> = buildList {
        for ((channel, own) in voices.groupBy { it.channel }.toSortedMap()) {
            val scored = own.map { score(it, voices) }
            add("$channel|voices=${own.size}|people=${own.distinctBy { it.person }.size}|recordings=${own.distinctBy { it.recording }.size}|with_other_recording=${scored.count { it.own != null }}")
            add("$channel|same_person|" + histogram(scored.mapNotNull { it.own }))
            add("$channel|other_person_best|" + histogram(scored.mapNotNull { it.stranger }))
            add("$channel|margin|" + histogram(scored.mapNotNull { s -> s.own?.let { it - (s.stranger ?: 0.0) } }))
            add("$channel|consistency|" + histogram(own.map { it.consistency }))
            add("$channel|speech_seconds|" + own.groupingBy { (it.speechMs / 5_000).coerceAtMost(12) * 5 }.eachCount().toSortedMap().entries.joinToString(" ") { "${it.key}:${it.value}" })
            // One segment is always consistent with itself; the number of segments is not stored, so these stand out here.
            add("$channel|consistency_is_one=${own.count { it.consistency >= 0.9999 }}")
            for (min in SCORES) for (margin in MARGINS) {
                val steady = scored.filter { it.voice.consistency >= VoiceAutoLearn.CONSISTENCY_MIN && it.voice.speechMs >= VoiceAutoLearn.MIN_SPEECH_MS }
                val taken = steady.filter { s -> s.best != null && s.best >= min && s.best - s.runnerUp >= margin }
                // The person has no profile yet: whoever is most alike must not take the voice.
                val strangers = steady.count { s -> s.stranger != null && s.stranger >= min && s.stranger - s.strangerRunnerUp >= margin }
                add("$channel|min=${n(min)}|margin=${n(margin)}|right=${taken.count { it.bestIsOwn }}|wrong=${taken.count { !it.bestIsOwn }}|wrong_without_profile=$strangers|of=${steady.size}")
            }
        }
    }

    private fun score(v: Voice, all: List<Voice>): Scored {
        val usable = all.filter { it.recording != v.recording && it.modelId == v.modelId && it.vector.size == v.vector.size }
        fun best(list: List<Voice>) = list.maxOfOrNull { VoiceMath.cosine(v.vector, it.vector) }
        val sameChannel = usable.filter { it.channel == v.channel }.groupBy { it.person }.mapValues { best(it.value)!! }
        val anyChannel = usable.groupBy { it.person }.mapValues { best(it.value)!! }
        fun runnerUp(except: Int?, alsoWithout: Int? = null) = anyChannel.filterKeys { it != except && it != alsoWithout }.values.maxOrNull() ?: 0.0
        val top = sameChannel.maxByOrNull { it.value }
        val stranger = sameChannel.filterKeys { it != v.person }.maxByOrNull { it.value }
        return Scored(v, sameChannel[v.person], top?.value, runnerUp(top?.key), top?.key == v.person, stranger?.value, runnerUp(stranger?.key, v.person))
    }

    private fun histogram(values: List<Double>): String = "n=${values.size} " +
        values.groupingBy { Math.floor(it / STEP + 1e-9).toInt() }.eachCount().toSortedMap().entries.joinToString(" ") { "${n(it.key * STEP)}:${it.value}" }

    private fun n(v: Double) = String.format(java.util.Locale.ROOT, "%.2f", v)

    /** Decisions that say nothing about who it is are left out. */
    val USABLE = setOf(VoiceMatcher.DECISION_AUTO, VoiceMatcher.DECISION_CANDIDATE, VoiceMatcher.DECISION_NONE, VoiceMatcher.DECISION_REJECTED)
}
