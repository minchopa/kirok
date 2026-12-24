package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * A long recording is transcribed in chunks, and the engine numbers the speakers of every chunk anew. This finds the same
 * person across the chunks by voice.
 *
 * Two speakers of one chunk are never joined: the engine heard them apart. Two groups are joined when they are alike enough
 * and nobody else is nearly as alike; in doubt they stay two people. A speaker with too little clear speech to compare
 * loses the label, not the words. All chunks are looked at together and the most alike go first, so neither the order of
 * the chunks nor the names inside them change the result.
 *
 * No Android and no storage in here: the vectors live as long as the call.
 */
object ChunkSpeakers {
    /** [words] count their time from [startMs], the place of the chunk in the recording. */
    class Chunk(val startMs: Long, val words: List<TranscriptWord>)

    /**
     * [same]: this alike is one person. [margin]: by so much the second best has to be less alike. [clear]: stretches of one
     * label less alike than this to its typical stretch are somebody else, numbered wrongly by the engine. [sure]: at least
     * this share of a label has to be one voice, or nobody can say whose it is. [speechMs]: speech of one speaker in one chunk
     * that is turned into vectors; more costs time.
     *
     * A result nobody could read is none: more than [maxExtra] people beyond the most the engine heard in any one chunk, or
     * more than [maxLostPercent] of the speech that had a label left without one.
     */
    data class Limits(
        val same: Double = 0.88,
        val margin: Double = 0.06,
        val clear: Double = 0.75,
        val sure: Double = 0.70,
        val speechMs: Long = 50_000L,
        val maxExtra: Int = 3,
        val maxLostPercent: Int = 30,
    )

    /**
     * The words of all chunks in recording time with speakers `speaker_1`, `speaker_2`, … that hold for the whole recording,
     * or null when the voices cannot be compared or the result is too poor ([Limits]). [people]: how many the user said there are, 0 when unknown. It is a hint:
     * joining ends there, but voices that are not alike are never joined to reach it. [embed] gets a stretch in recording time and may return null.
     */
    suspend fun match(chunks: List<Chunk>, people: Int = 0, limits: Limits = Limits(), embed: suspend (startMs: Long, endMs: Long) -> FloatArray?): List<TranscriptWord>? {
        val placed = chunks.sortedBy { it.startMs }.map { c -> c.words.map { it.copy(startMs = it.startMs + c.startMs, endMs = it.endMs + c.startMs) } }
        val voices = placed.flatMapIndexed { chunk, words -> voices(chunk, words, limits, embed) }
        val group = join(voices, people, limits)
        val names = HashMap<Int, String>()
        val out = placed.flatMapIndexed { chunk, words ->
            words.map { w ->
                val g = w.speaker?.let { group[chunk to it] }
                w.copy(speaker = g?.let { names.getOrPut(it) { "speaker_${names.size + 1}" } })
            }
        }
        val labelled = placed.flatten().filter { it.speaker != null }.sumOf { it.endMs - it.startMs }
        val lost = labelled - out.filter { it.speaker != null }.sumOf { it.endMs - it.startMs }
        val heard = placed.maxOfOrNull { words -> words.mapNotNull { it.speaker }.distinct().size } ?: 0
        return out.takeIf { names.isNotEmpty() && names.size - heard <= limits.maxExtra && lost * 100 <= labelled * limits.maxLostPercent }
    }

    private class Voice(val chunk: Int, val label: String, val vector: FloatArray, val ms: Long)

    /** The voices of one chunk that can be compared, in the order they are first heard. */
    private suspend fun voices(chunk: Int, words: List<TranscriptWord>, limits: Limits, embed: suspend (Long, Long) -> FloatArray?): List<Voice> {
        val said = Transcript.groupUtterances(words).flatMap { pieces(words.subList(it.wordStart, it.wordEnd)) }
        return words.mapNotNull { it.speaker }.distinct().mapNotNull { label ->
            val used = spans(label, said, limits.speechMs).mapNotNull { span ->
                currentCoroutineContext().ensureActive()
                embed(span.startMs, span.endMs)?.let { VoiceMath.l2Normalize(it) to span.durationMs }
            }
            val own = own(used, limits.clear)
            val ms = own.sumOf { it.second }
            if (ms < SegmentPicker.MIN_SPEECH_MS || ms < used.sumOf { it.second } * limits.sure) null else Voice(chunk, label, VoiceMath.l2Normalize(weighted(own)), ms)
        }
    }

    /** What the picker takes, and again from what it left, until there is [speechMs] of it. */
    private fun spans(label: String, said: List<SegmentPicker.Utterance>, speechMs: Long): List<SegmentPicker.TimeSpan> {
        val (mine, others) = said.partition { it.speaker == label }
        var own = mine
        val out = ArrayList<SegmentPicker.TimeSpan>()
        while (true) {
            val more = SegmentPicker.pick(own + others).picked.find { it.speaker == label }?.spans ?: return out
            for (span in more) if (out.sumOf { it.durationMs } < speechMs) out += span else return out
            own = own.filterNot { u -> more.any { it.startMs >= u.startMs && it.endMs <= u.endMs } }
        }
    }

    /**
     * Speech longer than one stretch, cut at its longest pauses. The picker takes the middle of the longest utterances, and
     * a turn of somebody else that got this label by mistake makes one long utterance with the turns around it.
     */
    private fun pieces(words: List<TranscriptWord>): List<SegmentPicker.Utterance> {
        val all = SegmentPicker.Utterance(words[0].speaker, words[0].startMs, words.last().endMs)
        val cut = (1 until words.size).maxByOrNull { words[it].startMs - words[it - 1].endMs }
        if (all.durationMs <= SegmentPicker.MAX_SEGMENT_MS || cut == null || words[cut].startMs <= words[cut - 1].endMs) return listOf(all)
        return pieces(words.subList(0, cut)) + pieces(words.subList(cut, words.size))
    }

    /** The stretches that sound like the one most like all the others. */
    private fun own(used: List<Pair<FloatArray, Long>>, clear: Double): List<Pair<FloatArray, Long>> {
        val typical = used.maxByOrNull { (v, _) -> used.sumOf { (o, ms) -> VoiceMath.cosine(v, o) * ms } } ?: return used
        return used.filter { VoiceMath.cosine(typical.first, it.first) >= clear }
    }

    private fun weighted(parts: List<Pair<FloatArray, Long>>) =
        FloatArray(parts[0].first.size) { d -> parts.sumOf { (v, ms) -> v[d].toDouble() * ms }.toFloat() }

    private class Group(val voices: List<Voice>) {
        val chunks = voices.map { it.chunk }.toSet()
        val centre = VoiceMath.l2Normalize(weighted(voices.map { it.vector to it.ms }))
        fun meets(other: Group) = chunks.any { it in other.chunks }
    }

    private fun join(voices: List<Voice>, people: Int, limits: Limits): Map<Pair<Int, String>, Int> {
        val groups = voices.map { Group(listOf(it)) }.toMutableList()
        // A number of people that is already reached is not undercut.
        while (people == 0 || groups.size > people) {
            val (a, b) = closest(groups, limits) ?: break
            groups[a] = Group((groups[a].voices + groups[b].voices).sortedBy(voices::indexOf))
            groups.removeAt(b)
        }
        return groups.flatMapIndexed { g, group -> group.voices.map { (it.chunk to it.label) to g } }.toMap()
    }

    /** The most alike two groups that may be one person, without a rival. */
    private fun closest(groups: List<Group>, limits: Limits): Pair<Int, Int>? {
        val like = Array(groups.size) { a -> DoubleArray(groups.size) { b -> if (a == b || groups[a].meets(groups[b])) NONE else VoiceMath.cosine(groups[a].centre, groups[b].centre) } }
        // The second best for [a] is somebody who was heard beside [b]. Anyone else may be the same person as [b], from another chunk.
        fun rival(a: Int, b: Int) = groups.indices.filter { it != b && groups[it].meets(groups[b]) }.maxOfOrNull { like[a][it] } ?: NONE
        return groups.indices.flatMap { a -> (a + 1 until groups.size).map { a to it } }
            .filter { (a, b) -> like[a][b] >= limits.same }.sortedByDescending { (a, b) -> like[a][b] }
            .firstOrNull { (a, b) -> like[a][b] - maxOf(rival(a, b), rival(b, a)) >= limits.margin }
    }

    private const val NONE = -2.0
}
