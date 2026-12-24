package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.voice.VoiceAutoLearn
import io.github.stopthinkingman.kirok.voice.VoiceMatcher
import io.github.stopthinkingman.kirok.voice.VoiceMath
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.voice.VoiceThresholds
import java.util.Locale

/**
 * Which voices the rules of the app would store as automatic samples, on speech whose speaker is known. The decisions are
 * those of [VoiceMatcher.match] and [VoiceAutoLearn.eligible] themselves; only the scores are summed up here.
 *
 * Each voice is tried against profiles made of other recordings, once with one confirmed sample a person and once with up to
 * [VoiceStore.MAX_SAMPLES_PER_PROFILE]. Test code only.
 */
object VoiceAcceptStats {
    class Segment(val person: Int, val sex: String, val clip: Int, val channel: String, val ms: Long, val vector: FloatArray)

    /** One speaker of one recording. A recording has the same number in both channels: it is the same speech. */
    class Voice(val person: Int, val sex: String, val recording: Int, val channel: String, val vector: FloatArray, val ms: Long, val consistency: Double, val segments: Int)

    private const val MODEL = "m"
    private const val MAX_SPEECH_MS = 40_000L

    /** Recordings of [clips] segments each, put together the way the app does it. */
    fun voices(segments: List<Segment>, clips: Int): List<Voice> = segments.groupBy { Triple(it.person, it.channel, it.clip / clips) }.mapNotNull { (key, all) ->
        var ms = 0L
        val used = all.filter { s -> (ms + s.ms <= MAX_SPEECH_MS).also { if (it) ms += s.ms } }
        if (used.size < 2 || all.size < clips) return@mapNotNull null
        Voice(key.first, all[0].sex, key.third, key.second, VoiceMath.meanNormalized(used.map { it.vector }), ms, VoiceMath.meanPairwiseCosine(used.map { it.vector }), used.size)
    }

    /** [higher]: limits above those of the app, to see what they would change. */
    fun report(voices: List<Voice>, higher: List<Double> = emptyList()): List<String> = buildList {
        for (c in channels(voices)) voices.filter { it.channel == c }.let { v ->
            add("$c|voices=${v.size}|people=${v.distinctBy { it.person }.size}|men=${people(v, "M")}|women=${people(v, "F")}|seconds=${v.minOf { it.ms } / 1000}-${v.maxOf { it.ms } / 1000}|" +
                "too_little_speech=${v.count { it.ms < VoiceAutoLearn.MIN_SPEECH_MS }}|inconsistent=${v.count { it.consistency < VoiceAutoLearn.CONSISTENCY_MIN }}")
        }
        for (profile in channels(voices)) for (voice in channels(voices)) for (many in listOf(false, true)) add(line(voices, profile, voice, many, higher))
    }

    private fun channels(v: List<Voice>) = v.map { it.channel }.distinct().sorted()
    private fun people(v: List<Voice>, sex: String) = v.filter { it.sex == sex }.distinctBy { it.person }.size

    private fun line(all: List<Voice>, profileChannel: String, voiceChannel: String, many: Boolean, higher: List<Double>): String {
        val tried = all.filter { it.channel == voiceChannel }
        val known = all.filter { it.channel == profileChannel }.groupBy { it.person }.mapValues { (_, v) -> v.sortedBy { it.recording } }
        val own = ArrayList<Double>(); val others = ArrayList<Double>(); val sameSex = ArrayList<Double>()
        var comparisons = 0; var ownTaken = 0; var ownTried = 0; var over = 0; var wrong = 0; var strangersTried = 0; var strangersTaken = 0
        var named = 0; var namedUnknown = 0; val raised = higher.associateWith { IntArray(3) }
        val limit = if (voiceChannel == VoiceThresholds.CHANNEL_CALL) VoiceAutoLearn.CALL_MIN else VoiceAutoLearn.MIC_MIN
        for (v in tried) {
            // The enrolled recording moves along with the tried one, so every recording is a profile and a voice.
            fun samples(of: List<Voice>): List<Voice> = of.filter { it.person != v.person || it.recording != v.recording }.let { s ->
                if (many) s.take(VoiceStore.MAX_SAMPLES_PER_PROFILE) else if (s.isEmpty()) s else listOf(s[v.recording % s.size])
            }
            val profiles = known.mapValues { (_, of) -> samples(of) }.filterValues { it.isNotEmpty() }
            for ((person, s) in profiles) {
                if (person != v.person && !many) continue // all of them, below
                val score = s.maxOf { VoiceMath.cosine(v.vector, it.vector) }
                comparisons += s.size
                if (person == v.person) own += score else {
                    others += score
                    if (s[0].sex == v.sex) sameSex += score
                    if (score >= limit) over++
                }
            }
            // Any recording of a person can be the one enrolled sample: the worst choice counts.
            if (!many) for ((person, of) in known) if (person != v.person) for (s in of) {
                val score = VoiceMath.cosine(v.vector, s.vector)
                comparisons++; others += score
                if (s.sex == v.sex) sameSex += score
                if (score >= limit) over++
            }
            val list = profiles.map { (person, s) -> VoiceMatcher.Profile(person.toLong(), "", samples = s.map { VoiceMatcher.Sample(MODEL, it.channel, it.vector) }) }
            // The name shown by itself, which needs less than a stored sample.
            fun name(by: List<VoiceMatcher.Profile>): VoiceMatcher.Match? = VoiceMatcher.match(v.vector, MODEL, v.channel, by)
                .takeIf { it.decision == VoiceMatcher.DECISION_AUTO && v.consistency >= VoiceThresholds.CONSISTENCY_MIN }
            fun taken(by: List<VoiceMatcher.Profile>): Long? = name(by)?.profileId
                ?.takeIf { VoiceAutoLearn.eligible(v.vector, MODEL, v.channel, v.ms, v.consistency, v.segments, it, by) }
            val without = list.filter { it.id != v.person.toLong() }
            if (v.person in profiles) {
                ownTried++; taken(list)?.let { if (it == v.person.toLong()) ownTaken++ else wrong++ }
                if (name(list)?.let { it.profileId != v.person.toLong() } == true) named++
            }
            if (name(without) != null) namedUnknown++
            for ((min, n) in raised) {
                if (v.person in profiles) taken(list)?.takeIf { name(list)!!.score!! >= min }?.let { n[if (it == v.person.toLong()) 0 else 1]++ }
                if (taken(without) != null && name(without)!!.score!! >= min) n[2]++
            }
            // Nobody has named this person yet: whoever is most alike must not get the voice.
            strangersTried++; if (taken(without) != null) strangersTaken++
        }
        return "profile=$profileChannel|voice=$voiceChannel|samples=${if (many) "many" else "one"}|comparisons=$comparisons|" +
            "other_scores=${others.size}|other_max=${n(others.maxOrNull())}|other_same_sex=${sameSex.size}|other_same_sex_max=${n(sameSex.maxOrNull())}|other_p99.9=${n(quantile(others, 0.999))}|" +
            "own_scores=${own.size}|own_median=${n(quantile(own, 0.5))}|own_p5=${n(quantile(own, 0.05))}|" +
            "limit=${n(limit)}|other_at_or_over_limit=$over|own_at_or_over_limit=${own.count { it >= limit }}|" +
            "stored_right=$ownTaken/$ownTried|stored_wrong=$wrong/$ownTried|stored_wrong_unknown_person=$strangersTaken/$strangersTried|" +
            "named_wrong=$named/$ownTried|named_wrong_unknown_person=$namedUnknown/$strangersTried" +
            raised.entries.joinToString("") { (min, n) -> "|at_${n(min)}:right=${n[0]},wrong=${n[1]},wrong_unknown_person=${n[2]}" }
    }

    private fun quantile(v: List<Double>, q: Double): Double? = v.sorted().let { if (it.isEmpty()) null else it[((it.size - 1) * q).toInt()] }
    private fun n(v: Double?) = if (v == null) "-" else String.format(Locale.ROOT, "%.4f", v)
}
