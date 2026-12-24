package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizationRules.Segment
import kotlin.math.sqrt

/**
 * Second look at the speakers sherpa found. It groups voices by short windows, so one person falls apart into several
 * speakers, the more so the longer the recording, and similar voices land in one group. Here every stretch of speech gets
 * its own voice embedding, stretches of one voice are joined, and each stretch then goes to the voice nearest to it.
 *
 * [SAME] was set on meetings of three and checked on others with other people (public corpus, STATUS.md M3 device stage).
 */
object SpeakerRegroup {
    /** Two groups of stretches this similar are one person. */
    const val SAME = 0.80f
    /** Too short for an embedding: goes with its neighbour in time. */
    const val MIN_EMBED_MS = 1_000L
    /** Shorter stretches do not shape a voice, they are only assigned to one. */
    const val MIN_SHAPE_MS = 2_000L
    /** A voice with less speech than this is noise or a mix of two, not one more person. */
    const val MIN_VOICE_MS = 10_000L
    /** A person the user counted may have said little: the speech a voice needs then, tried in this order. */
    private val COUNTED_MS = listOf(MIN_VOICE_MS, 5_000L, MIN_SHAPE_MS)
    private const val ROUNDS = 5

    /** [count]: how many people there are when the user said so, else 0. [embed] may return null for a stretch it cannot use. */
    fun regroup(segments: List<Segment>, count: Int = 0, embed: (Segment) -> FloatArray?): List<Segment> {
        val length = segments.map { it.endMs - it.startMs }
        val voice = segments.indices.map { i -> if (length[i] >= MIN_EMBED_MS) embed(segments[i])?.let(::unit) else null }
        val shaping = segments.indices.filter { voice[it] != null && length[it] >= MIN_SHAPE_MS }
        if (shaping.isEmpty()) return segments
        var centres = join(shaping.map { voice[it]!! }, shaping.map { length[it] }, count)
        var at = nearest(voice, centres)
        repeat(ROUNDS) {
            centres = centres.mapIndexed { k, old ->
                val own = shaping.filter { at[it] == k }
                if (own.isEmpty()) old else unit(sum(own.map { voice[it]!! }, own.map { length[it] }))
            }
            val next = nearest(voice, centres)
            // Moving the voices must not lose one of them.
            if (next.distinct().size < at.distinct().size) return@repeat
            at = next
        }
        val known = segments.indices.filter { at[it] >= 0 }
        return segments.mapIndexed { i, s ->
            s.copy(speakerId = if (at[i] >= 0) at[i] else at[known.minBy { kotlin.math.abs(segments[it].startMs - s.startMs) }])
        }
    }

    /**
     * The voices with enough speech after joining. With the user's [count] there are never fewer, as long as so many
     * stretches can carry a voice at all; with less speech than that every stretch is a voice of its own.
     */
    private fun join(voices: List<FloatArray>, lengths: List<Long>, count: Int): List<FloatArray> {
        val g = Groups(voices, lengths)
        val wanted = minOf(count, voices.size)
        val people = COUNTED_MS.associateWith { mutableListOf(g.people(it)) }
        while (g.joinClosest(SAME)) people.forEach { (least, n) -> n += g.people(least) }
        if (wanted == 0) return g.voices(minOf(MIN_VOICE_MS, g.longest() / 2), Int.MAX_VALUE)
        // Joined more than the number allows: again, up to the last step that still had so many.
        val (least, steps) = people.firstNotNullOf { (least, n) -> n.indexOfLast { it >= wanted }.takeIf { it >= 0 }?.let { least to it } }
        val counted = Groups(voices, lengths)
        repeat(steps) { counted.joinClosest(SAME) }
        // More than the number: those who speak most are the people, the rest is spread over them.
        return counted.voices(least, wanted)
    }

    private class Groups(voices: List<FloatArray>, lengths: List<Long>) {
        private val n = voices.size
        private val sums = Array(n) { i -> FloatArray(voices[i].size) { voices[i][it] * lengths[i] } }
        private val centre = Array(n) { voices[it] }
        private val ms = LongArray(n) { lengths[it] }
        private val alive = BooleanArray(n) { true }
        private val like = Array(n) { i -> FloatArray(i) { dot(centre[i], centre[it]) } }

        fun people(least: Long) = (0 until n).count { alive[it] && ms[it] >= least }
        fun longest() = (0 until n).filter { alive[it] }.maxOf { ms[it] }
        fun voices(least: Long, most: Int) = (0 until n).filter { alive[it] && ms[it] >= least }.sortedByDescending { ms[it] }.take(most).map { centre[it] }

        /** False: no two groups are at least [alike]. */
        fun joinClosest(alike: Float): Boolean {
            var a = -1; var b = -1; var best = -2f
            for (i in 0 until n) if (alive[i]) for (j in 0 until i) if (alive[j] && like[i][j] > best) { best = like[i][j]; a = j; b = i }
            if (a < 0 || best < alike) return false
            for (d in sums[a].indices) sums[a][d] += sums[b][d]
            ms[a] += ms[b]; alive[b] = false; centre[a] = unit(sums[a])
            for (k in 0 until n) if (alive[k] && k != a) dot(centre[a], centre[k]).let { if (k < a) like[a][k] = it else like[k][a] = it }
            return true
        }
    }

    private fun nearest(voice: List<FloatArray?>, centres: List<FloatArray>) =
        voice.map { v -> if (v == null) -1 else centres.indices.maxBy { dot(v, centres[it]) } }

    private fun sum(voices: List<FloatArray>, weights: List<Long>) =
        FloatArray(voices[0].size) { d -> var s = 0f; for (i in voices.indices) s += voices[i][d] * weights[i]; s }

    private fun dot(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(dot(v, v))
        return if (n > 0f) FloatArray(v.size) { v[it] / n } else v
    }
}
