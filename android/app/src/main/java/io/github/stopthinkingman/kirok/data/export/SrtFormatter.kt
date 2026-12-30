package io.github.stopthinkingman.kirok.data.export

import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance

data class SrtCue(val index: Int, val startMs: Long, val endMs: Long, val text: String)

/**
 * SRT subtitles from the effective transcript (§6.10). Built from [EffectiveUtterance] + the original words directly
 * (not a re-grouped transcript, so corrected utterances keep their boundaries):
 *  - uncorrected utterances are split on word timings every 6 s or 60 chars,
 *  - a corrected utterance is one cue over the utterance span,
 *  - speaker names as a `[이름] ` prefix.
 * Checks: numbering 1..n, start < end, no overlap (an end is cut at the next start), no `-->` or blank lines in text.
 * A transcript without word timings has no SRT (null).
 */
object SrtFormatter {
    const val MAX_CUE_MS = 6_000L
    const val MAX_CUE_CHARS = 60

    fun cues(t: Transcript, eff: List<EffectiveUtterance>, aliases: Map<String, String>, speakerNames: Boolean): List<SrtCue>? {
        if (t.words.isEmpty() || eff.isEmpty() || eff.first().wordStart < 0) return null
        // [t] may carry the corrections already: there a corrected utterance is one word (EffectiveTranscript.toTranscript).
        val corrected = t.words.size != eff.last().wordEnd
        var at = 0
        val raw = mutableListOf<Triple<Long, Long, String>>()
        for (u in eff) {
            val prefix = if (speakerNames && u.speaker != null) "[${SpeakerLabels.display(u.speaker, aliases)}] " else ""
            val from = if (corrected) at else u.wordStart
            at = from + if (u.textEdited && corrected) 1 else u.wordEnd - u.wordStart
            if (u.textEdited) {
                raw += Triple(u.startMs, u.endMs, prefix + u.text)
                continue
            }
            val words = t.words.subList(from, at)
            var start = 0
            for (i in 1..words.size) {
                val chunk = words.subList(start, i)
                val text = Transcript.joinWords(chunk.map { it.text })
                val split = i == words.size ||
                    words[i].endMs - chunk.first().startMs > MAX_CUE_MS ||
                    text.length + 1 + words[i].text.trim().length > MAX_CUE_CHARS
                if (split) {
                    raw += Triple(chunk.first().startMs, chunk.last().endMs, prefix + text)
                    start = i
                }
            }
        }
        val sorted = raw.map { (s, e, x) -> Triple(s.coerceAtLeast(0), e, clean(x)) }.filter { it.third.isNotEmpty() }.sortedBy { it.first }
        val out = mutableListOf<SrtCue>()
        for ((k, c) in sorted.withIndex()) {
            val next = sorted.getOrNull(k + 1)?.first
            var end = maxOf(c.second, c.first + 1)
            if (next != null && end > next) end = next
            if (end <= c.first) continue // fully covered by the next cue start: dropped
            out += SrtCue(out.size + 1, c.first, end, c.third)
        }
        return out
    }

    fun build(t: Transcript, eff: List<EffectiveUtterance>, aliases: Map<String, String>, speakerNames: Boolean = true): String? =
        cues(t, eff, aliases, speakerNames)?.joinToString("\n") { c -> "${c.index}\n${time(c.startMs)} --> ${time(c.endMs)}\n${c.text}\n" }

    /** Text may not contain the arrow or blank lines (they end a cue). */
    fun clean(text: String): String = text.replace("-->", "→").replace(Regex("\\s*\\n\\s*"), " ").trim()

    fun time(ms: Long): String {
        val h = ms / 3_600_000
        val m = ms / 60_000 % 60
        val s = ms / 1000 % 60
        return "%02d:%02d:%02d,%03d".format(h, m, s, ms % 1000)
    }

    /** Parser used by tests and as a self-check: returns null when the file breaks the SRT rules above. */
    fun parse(srt: String): List<SrtCue>? {
        val blocks = srt.trim().split(Regex("\\n\\n+"))
        val re = Regex("^(\\d{2}):(\\d{2}):(\\d{2}),(\\d{3}) --> (\\d{2}):(\\d{2}):(\\d{2}),(\\d{3})$")
        val out = mutableListOf<SrtCue>()
        for (b in blocks) {
            val lines = b.lines()
            if (lines.size < 3) return null
            val idx = lines[0].toIntOrNull() ?: return null
            val m = re.matchEntire(lines[1]) ?: return null
            val g = m.groupValues.drop(1).map { it.toLong() }
            val s = g[0] * 3_600_000 + g[1] * 60_000 + g[2] * 1000 + g[3]
            val e = g[4] * 3_600_000 + g[5] * 60_000 + g[6] * 1000 + g[7]
            val text = lines.drop(2).joinToString("\n")
            if (idx != out.size + 1 || s >= e || "-->" in text || text.isBlank()) return null
            if (out.isNotEmpty() && s < out.last().endMs) return null
            out += SrtCue(idx, s, e, text)
        }
        return out
    }
}
