package io.github.stopthinkingman.kirok.data.guess

import io.github.stopthinkingman.kirok.util.Hashing

/**
 * Pure rules of the "추측 보정" layer (M2). A guess never changes the transcript by itself: it names one occurrence
 * (`nth`, case-sensitive, from 0) of `from` in the current utterance text and the text to put there once accepted.
 */
object GuessRules {
    const val MIN_FROM = 2
    const val MAX_PER_UTTERANCE = 20

    data class Span(val start: Int, val endExclusive: Int) {
        fun overlaps(o: Span) = start < o.endExclusive && o.start < endExclusive
    }

    data class Guess(val id: Long, val from: String, val to: String, val nth: Int)

    data class Applied(val text: String, val appliedIds: List<Long>, val skippedIds: List<Long>)

    /** sha256 hex, first 16 chars: the same value as `PolishRules.sourceHash`. */
    fun hash(text: String): String = Hashing.sha256Hex(text).take(16)

    /** Non-overlapping, case-sensitive occurrences from the left. */
    fun occurrences(text: String, from: String): List<Span> {
        if (from.isEmpty()) return emptyList()
        val out = mutableListOf<Span>()
        var i = text.indexOf(from)
        while (i >= 0) {
            out += Span(i, i + from.length)
            i = text.indexOf(from, i + from.length)
        }
        return out
    }

    fun locate(text: String, from: String, nth: Int): Span? = if (nth < 0) null else occurrences(text, from).getOrNull(nth)

    /**
     * Applies the guesses that do not overlap, from the end so earlier positions never move. Overlaps keep the one that
     * starts first (a tie keeps the longer, then the lower id); the rest, and guesses whose occurrence is gone, are skipped.
     */
    fun apply(text: String, guesses: List<Guess>): Applied {
        val located = mutableListOf<Pair<Guess, Span>>()
        val skipped = mutableListOf<Long>()
        for (g in guesses) {
            val s = locate(text, g.from, g.nth)
            if (s == null) skipped += g.id else located += g to s
        }
        val kept = mutableListOf<Pair<Guess, Span>>()
        for (p in located.sortedWith(compareBy({ it.second.start }, { -(it.second.endExclusive - it.second.start) }, { it.first.id }))) {
            if (kept.any { it.second.overlaps(p.second) }) skipped += p.first.id else kept += p
        }
        val sb = StringBuilder(text)
        for ((g, s) in kept.sortedByDescending { it.second.start }) sb.replace(s.start, s.endExclusive, g.to)
        return Applied(sb.toString(), kept.map { it.first.id }, skipped)
    }

    /**
     * The `nth` of an occurrence [span] of [from] in the old text after the [applied] old-text spans were replaced
     * (span → replacement), or null when it overlapped one of them or is no longer that same occurrence in [newText].
     */
    fun shiftedNth(newText: String, from: String, span: Span, applied: List<Pair<Span, String>>): Int? {
        if (applied.any { it.first.overlaps(span) }) return null
        val delta = applied.filter { it.first.endExclusive <= span.start }
            .sumOf { it.second.length - (it.first.endExclusive - it.first.start) }
        val start = span.start + delta
        val nth = occurrences(newText, from).indexOfFirst { it.start == start }
        return nth.takeIf { it >= 0 }
    }

    /**
     * Glossary → guess candidates for one utterance (ids are 0). A mis-hearing matches case-insensitively, the stored
     * `from` is the text as it stands. Skipped: mis-hearings shorter than [MIN_FROM], places that already read as the
     * term itself (e.g. term "김민수", mis-hearing "민수" inside "김민수"). Overlaps keep the longer `from`; at most
     * [MAX_PER_UTTERANCE] per utterance, in text order.
     */
    fun fromGlossary(text: String, terms: List<Pair<String, List<String>>>): List<Guess> {
        data class Cand(val span: Span, val from: String, val to: String)
        val cands = mutableListOf<Cand>()
        for ((term, misheard) in terms) {
            if (term.isBlank()) continue
            val termSpans = occurrences(text, term)
            for (m in misheard.map { it.trim() }.distinct()) {
                if (m.length < MIN_FROM || m == term) continue
                for (r in Regex(Regex.escape(m), RegexOption.IGNORE_CASE).findAll(text)) {
                    val span = Span(r.range.first, r.range.last + 1)
                    val from = r.value
                    if (from == term) continue
                    if (termSpans.any { it.start <= span.start && span.endExclusive <= it.endExclusive }) continue
                    cands += Cand(span, from, term)
                }
            }
        }
        val kept = mutableListOf<Cand>()
        for (c in cands.sortedWith(compareBy({ -(it.span.endExclusive - it.span.start) }, { it.span.start }, { it.to }))) {
            if (kept.none { it.span.overlaps(c.span) }) kept += c
        }
        return kept.sortedBy { it.span.start }.mapNotNull { c ->
            val nth = occurrences(text, c.from).indexOfFirst { it.start == c.span.start }
            if (nth < 0) null else Guess(0, c.from, c.to, nth)
        }.take(MAX_PER_UTTERANCE)
    }

    /**
     * Banner text of the review view from the sources of the guesses shown. Says "추측" in every variant (rule 10).
     */
    fun notice(sources: Set<String>): String = when {
        sources.isEmpty() || sources == setOf(SOURCE_GLOSSARY) ->
            "용어집을 기준으로 추측한 보정입니다. 틀릴 수 있어요. 수락한 것만 전사문에 반영됩니다."
        SOURCE_GLOSSARY in sources ->
            "용어집과 AI가 추측한 보정입니다. 틀릴 수 있어요. 수락한 것만 전사문에 반영됩니다."
        else -> "AI가 추측한 보정입니다. 틀릴 수 있어요. 수락한 것만 전사문에 반영됩니다."
    }

    fun sourceLabel(source: String): String = if (source == SOURCE_AI) "AI 추측" else "용어집 추측"

    /** Utterance tag in the 원문 view for an edited utterance. */
    fun editTag(origin: String?): String = when (origin) {
        SOURCE_GLOSSARY -> "· 용어집 보정(수락)"
        SOURCE_AI -> "· AI 보정(수락)"
        else -> "· 수정됨"
    }

    /** `glossary` and `ai` mixed in one utterance → `ai`. */
    fun originOf(sources: Collection<String>): String = if (SOURCE_AI in sources) SOURCE_AI else SOURCE_GLOSSARY

    const val SOURCE_GLOSSARY = "glossary"
    const val SOURCE_AI = "ai"
}
