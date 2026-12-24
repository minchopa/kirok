package io.github.stopthinkingman.kirok.data.model

import kotlinx.serialization.Serializable

@Serializable
data class TranscriptWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val speaker: String? = null,
)

@Serializable
data class Utterance(
    val speaker: String?,
    val startMs: Long,
    val endMs: Long,
    /** Index range into the flat word list (inclusive start, exclusive end). */
    val wordStart: Int,
    val wordEnd: Int,
    val text: String,
)

@Serializable
data class Transcript(
    val text: String,
    val words: List<TranscriptWord> = emptyList(),
    val diarized: Boolean = false,
    val engine: String? = null,
    val usageMicros: Long? = null,
    /** Why there are no speakers: on-device (too long, no memory, no model, ...) or remote (`DiarizeNotes`). */
    val diarizeNote: String? = null,
    /** [BY_DEVICE]: the speakers were added on this phone after a transcription without speakers. */
    val diarizedBy: String? = null,
    /** Speaker → place in the palette, once separated again: who was there before keeps the color. Null: by appearance. */
    val colors: Map<String, Int>? = null,
) {
    val speakers: List<String> get() = words.mapNotNull { it.speaker }.distinct()

    /** Place in the palette of each of [shown] (in order of appearance). One without a stored place takes the next free one. */
    fun colorsOf(shown: List<String>): Map<String, Int> {
        val kept = colors.orEmpty().filterKeys { it in shown }
        val free = generateSequence(0) { it + 1 }.filter { it !in kept.values }.iterator()
        return shown.distinct().associateWith { kept[it] ?: free.next() }
    }

    fun utterances(): List<Utterance> = groupUtterances(words)

    companion object {
        const val BY_DEVICE = "ondevice"

        /** Groups consecutive words by speaker into utterances. */
        fun groupUtterances(words: List<TranscriptWord>, maxGapMs: Long = 4_000): List<Utterance> {
            if (words.isEmpty()) return emptyList()
            val out = mutableListOf<Utterance>()
            var start = 0
            for (i in 1..words.size) {
                val split = i == words.size ||
                    words[i].speaker != words[i - 1].speaker ||
                    words[i].startMs - words[i - 1].endMs > maxGapMs
                if (split) {
                    val slice = words.subList(start, i)
                    out += Utterance(
                        speaker = slice.first().speaker,
                        startMs = slice.first().startMs,
                        endMs = slice.last().endMs,
                        wordStart = start,
                        wordEnd = i,
                        text = joinWords(slice.map { it.text }),
                    )
                    start = i
                }
            }
            return out
        }

        fun joinWords(tokens: List<String>): String {
            val sb = StringBuilder()
            for (t in tokens) {
                if (sb.isNotEmpty() && !t.startsWith(" ") && t.firstOrNull()?.let { it in ".,!?;:)" } != true) sb.append(' ')
                sb.append(t.trim())
            }
            return sb.toString()
        }
    }
}

object SpeakerLabels {
    private val NUMERIC = Regex("^(?:speaker[ _-]?)?(\\d+)$", RegexOption.IGNORE_CASE)
    private val LETTER = Regex("^(?:speaker[ _-]?)([A-Za-z])$", RegexOption.IGNORE_CASE)

    private val spk = Regex("""spk[: _-]?(\d+)""", RegexOption.IGNORE_CASE)

    fun requested(active: List<String>, names: Map<String, String>, users: Set<String>, enabled: Boolean): Map<String, String> {
        if (!enabled) return emptyMap()
        val ids = active.filterNot(users::contains)
        val labels = active.map(names::getValue)
        if (ids.size > 12 || labels.distinct().size != labels.size || labels.any { it.length > 64 }) return emptyMap()
        return ids.associateBy(names::getValue)
    }

    fun accepted(labels: List<SpeakerLabel>, requested: Map<String, String>, users: Set<String>,
                 current: Map<String, String>): Map<String, String> {
        val names = current.toMutableMap()
        val updates = mutableMapOf<String, String>()
        for (label in labels) {
            val id = requested[label.id] ?: continue
            if (id in users || id in updates || id !in names || label.confidence != "high") continue
            val name = label.name.trim()
            if (name.isBlank() || name.length > 30 || name.startsWith("화자 ") || name.any { it.isISOControl() }) continue
            if (names.any { it.key != id && it.value == name }) continue
            updates[id] = name
            names[id] = name
        }
        return updates
    }

    /**
     * What every speaker of a recording is called, on the screen and everywhere the transcript goes. [ids]: all of them
     * ([io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript.ids]), or two places would count differently.
     */
    fun names(ids: List<String>, aliases: Map<String, String>): Map<String, String> =
        defaults(ids, aliases).mapValues { (id, label) -> aliases[id]?.takeIf { it.isNotBlank() } ?: label }

    /**
     * The numbers of the speakers. Separated again, the labels go on after the ones that were used (speaker_3, speaker_4),
     * so that no name moves to someone else; on the screen they start at 1 again. Transcripts that have a speaker 1
     * keep their numbers, which the summaries made from them mention.
     *
     * A "화자 N" the user wrote as a name stands: a speaker without a name who would be called the same gets the next number
     * that nobody has.
     */
    fun defaults(ids: List<String>, aliases: Map<String, String>): Map<String, String> {
        val unique = ids.distinct()
        val shown = unique.map { display(it) }
        val numbers = unique.map(::number)
        val sequential = shown.distinct().size != unique.size || "화자" in shown || unique.any { spk.matches(it) } || 0 in numbers
        val base = when {
            sequential -> unique.indices.map { it + 1 }
            null !in numbers && numbers.minOfOrNull { it!! } != 1 -> numbers.filterNotNull().sorted().let { all -> numbers.map { all.indexOf(it) + 1 } }
            else -> null
        }
        val labels = base?.map { "화자 $it" } ?: shown
        val written = unique.mapNotNullTo(mutableSetOf()) { id -> aliases[id]?.let { WRITTEN.matchEntire(it.trim()) }?.let { "화자 ${it.groupValues[1].toBigInteger()}" } }
        val free = generateSequence(unique.size + 1) { it + 1 }.map { "화자 $it" }.filter { it !in written && it !in labels }.iterator()
        return unique.mapIndexed { i, id -> id to if (labels[i] in written && aliases[id].isNullOrBlank()) free.next() else labels[i] }.toMap()
    }

    private val WRITTEN = Regex("화자\\s*(\\d+)")

    /** "speaker_3" and "3" → 3. Null: a label without a number of this kind. */
    fun number(raw: String): Int? = NUMERIC.matchEntire(raw.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Human readable default label for a raw diarization label: "speaker_1"/"1"/"A" → "화자 1". */
    fun display(raw: String?, aliases: Map<String, String> = emptyMap()): String {
        if (raw == null) return "화자"
        aliases[raw]?.takeIf { it.isNotBlank() }?.let { return it }
        spk.matchEntire(raw.trim())?.groupValues?.get(1)?.toIntOrNull()?.let { return "화자 ${it + 1L}" }
        NUMERIC.matchEntire(raw.trim())?.groupValues?.get(1)?.toIntOrNull()?.let { return "화자 ${it.coerceAtLeast(1)}" }
        LETTER.matchEntire(raw.trim())?.let { return "화자 ${it.groupValues[1].uppercase()}" }
        return "화자"
    }
}
