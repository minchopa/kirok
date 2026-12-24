package io.github.stopthinkingman.kirok.data.transcript

import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.model.SpeakerLabels
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter

/**
 * One utterance of the "effective" transcript: the immutable original (`transcriptJson`) with the user's overlay
 * edits applied (V3_PLAUD_PLAN.md §6.4). [n] is the stable utterance number used by evidence and citations.
 */
data class EffectiveUtterance(
    val n: Int,
    val speaker: String?,
    val originalSpeaker: String?,
    val startMs: Long,
    val endMs: Long,
    val wordStart: Int,
    val wordEnd: Int,
    val text: String,
    val originalText: String,
    val textEdited: Boolean,
    val speakerEdited: Boolean,
) {
    val edited: Boolean get() = textEdited || speakerEdited
}

/**
 * Display, search, Ask, export and summaries all read this one view. Edits never trigger a re-transcription.
 */
object EffectiveTranscript {
    /** Whole-text edit of a transcript without word timings. */
    const val WHOLE = -1

    fun build(t: Transcript, edits: List<TranscriptEditEntity>): List<EffectiveUtterance> {
        val byStart = edits.associateBy { it.wordStart }
        if (t.words.isEmpty()) {
            val e = byStart[WHOLE]
            val text = e?.text?.takeIf { it.isNotBlank() } ?: t.text
            return listOf(EffectiveUtterance(0, null, null, 0, 0, WHOLE, WHOLE, text, t.text, text != t.text, false))
        }
        return t.utterances().mapIndexed { i, u ->
            val e = byStart[u.wordStart]
            val text = e?.text?.takeIf { it.isNotBlank() } ?: u.text
            val speaker = e?.speaker?.takeIf { it.isNotBlank() } ?: u.speaker
            EffectiveUtterance(
                n = i, speaker = speaker, originalSpeaker = u.speaker, startMs = u.startMs, endMs = u.endMs,
                wordStart = u.wordStart, wordEnd = u.wordEnd, text = text, originalText = u.text,
                textEdited = text != u.text, speakerEdited = speaker != u.speaker,
            )
        }
    }

    /**
     * Prompt / Ask text. v2 format `[03:12] 김팀장: …`; with [numbered] (only when the bridge advertises evidence)
     * `[u12 03:12] 김팀장: …` so results can point back at utterances.
     */
    fun format(list: List<EffectiveUtterance>, aliases: Map<String, String>, numbered: Boolean = false, timed: Boolean = true): String {
        val names = names(list, aliases)
        if (list.size == 1 && list[0].wordStart == WHOLE) return list[0].text
        return list.joinToString("\n") { u ->
            val who = if (u.speaker != null) SpeakerLabels.display(u.speaker, names) + ": " else ""
            val ts = TranscriptFormatter.timestamp(u.startMs)
            when {
                numbered -> "[u${u.n} $ts] $who${u.text}"
                timed -> "[$ts] $who${u.text}"
                else -> "$who${u.text}"
            }
        }
    }

    /** Plain body written back to `recordings.transcriptText` so FTS and the text fallback see the corrections. */
    fun plainText(list: List<EffectiveUtterance>): String =
        if (list.size == 1 && list[0].wordStart == WHOLE) list[0].text else list.joinToString("\n") { it.text }

    /**
     * A [Transcript] carrying the corrections, for consumers that take a transcript (export). Edited utterances become
     * one "word" spanning the utterance (its word timings no longer match the text); others keep their words.
     */
    fun toTranscript(t: Transcript, list: List<EffectiveUtterance>): Transcript {
        if (list.none { it.edited }) return t
        if (t.words.isEmpty()) return t.copy(text = plainText(list))
        val words = list.flatMap { u ->
            if (!u.edited) t.words.subList(u.wordStart, u.wordEnd)
            else if (!u.textEdited) t.words.subList(u.wordStart, u.wordEnd).map { it.copy(speaker = u.speaker) }
            else listOf(io.github.stopthinkingman.kirok.data.model.TranscriptWord(u.text, u.startMs, u.endMs, u.speaker))
        }
        return t.copy(text = plainText(list), words = words)
    }

    /** Every speaker of the recording: the ones of the transcript, also when none of their utterances is left, then the ones added by hand. */
    fun ids(list: List<EffectiveUtterance>): List<String> {
        val own = list.mapNotNull { it.originalSpeaker }.distinct()
        return own + (speakers(list) - own.toSet()).sortedWith(compareBy({ SpeakerLabels.number(it) ?: Int.MAX_VALUE }, { it }))
    }

    /** The one place that says what the speakers are called: screen, export, copy, summary, question and PC use it. */
    fun names(list: List<EffectiveUtterance>, aliases: Map<String, String>): Map<String, String> = SpeakerLabels.names(ids(list), aliases)

    /** Speakers in order of first appearance, including labels introduced by edits. */
    fun speakers(list: List<EffectiveUtterance>): List<String> = list.mapNotNull { it.speaker }.distinct()

    /** Find & replace preview: utterances whose text changes, with the new text. */
    fun replaceAll(list: List<EffectiveUtterance>, find: String, replace: String, ignoreCase: Boolean = true): List<Pair<EffectiveUtterance, String>> {
        if (find.isBlank()) return emptyList()
        return list.mapNotNull { u ->
            val next = u.text.replace(find, replace, ignoreCase)
            if (next != u.text && next.isNotBlank()) u to next else null
        }
    }

    fun count(list: List<EffectiveUtterance>, find: String, ignoreCase: Boolean = true): Int {
        if (find.isBlank()) return 0
        return list.sumOf { u -> Regex(Regex.escape(find), if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()).findAll(u.text).count() }
    }

    /**
     * "이후 발화도 모두": the utterances from [from] up to (excluding) the next original speaker change — the
     * range a speaker correction applies to.
     */
    fun speakerRun(list: List<EffectiveUtterance>, from: Int): List<EffectiveUtterance> {
        val start = list.getOrNull(from) ?: return emptyList()
        val out = mutableListOf(start)
        for (i in from + 1 until list.size) {
            if (list[i].originalSpeaker != start.originalSpeaker) break
            out += list[i]
        }
        return out
    }
}
