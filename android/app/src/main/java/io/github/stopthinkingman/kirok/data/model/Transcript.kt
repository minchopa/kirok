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
    /** On-device only: why speaker diarization was skipped (too long, no memory, no model, ...). */
    val diarizeNote: String? = null,
) {
    val speakers: List<String> get() = words.mapNotNull { it.speaker }.distinct()

    fun utterances(): List<Utterance> = groupUtterances(words)

    companion object {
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

    private val spk = Regex("""spk[ _-]?(\d+)""", RegexOption.IGNORE_CASE)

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

    fun names(ids: List<String>, aliases: Map<String, String>): Map<String, String> {
        val unique = ids.distinct()
        val defaults = unique.map { display(it) }
        val sequential = defaults.distinct().size != unique.size || "화자" in defaults ||
            unique.any { spk.matches(it) || NUMERIC.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() == 0 }
        return unique.mapIndexed { i, id ->
            id to (aliases[id]?.takeIf { it.isNotBlank() } ?: if (sequential) "화자 ${i + 1}" else defaults[i])
        }.toMap()
    }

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
