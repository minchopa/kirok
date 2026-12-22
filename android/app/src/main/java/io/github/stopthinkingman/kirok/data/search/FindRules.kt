package io.github.stopthinkingman.kirok.data.search

import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance

/** Pure in-transcript find rules: per-utterance ranges, total occurrences and non-wrapping prev/next. */
object FindRules {
    data class Hit(val utterance: Int, val range: IntRange)

    data class Result(
        val hits: List<Hit>,
        val ranges: Map<Int, List<IntRange>>,
    ) {
        val total: Int get() = hits.size
        val isEmpty: Boolean get() = hits.isEmpty()
        fun utteranceAt(index: Int?): Int? = index?.let { hits.getOrNull(it)?.utterance }
        fun rangesAt(utterance: Int): List<IntRange> = ranges[utterance].orEmpty()
    }

    fun tokens(query: String): List<String> =
        query.split(Regex("\\s+")).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    /** Highlight ranges for one already rendered text (word rows may join punctuation differently from u.text). */
    fun rangesInText(text: String, query: String): List<IntRange> = SearchHits.matchRanges(text, tokens(query))

    fun find(utterances: List<EffectiveUtterance>, query: String): Result {
        val toks = tokens(query)
        if (toks.isEmpty()) return Result(emptyList(), emptyMap())
        val hits = mutableListOf<Hit>()
        val ranges = mutableMapOf<Int, List<IntRange>>()
        utterances.forEachIndexed { idx, u ->
            val text = u.text
            hits += occurrences(text, toks).map { Hit(idx, it) }
            val merged = SearchHits.matchRanges(text, toks)
            if (merged.isNotEmpty()) ranges[idx] = merged
        }
        return Result(hits, ranges)
    }

    /** Every match of [toks] in [text] in hit order (start, then end); the same list [find] counts for one utterance. */
    private fun occurrences(text: String, toks: List<String>): List<IntRange> {
        val out = mutableListOf<IntRange>()
        for (token in toks) {
            var from = 0
            while (from <= text.length) {
                val at = text.indexOf(token, from, ignoreCase = true)
                if (at < 0) break
                out += at until (at + token.length)
                from = at + 1
            }
        }
        out.sortWith(compareBy({ it.first }, { it.last }))
        return out
    }

    /** The current match: its utterance and its order among that utterance's matches (0-based). */
    data class Current(val utterance: Int, val ordinal: Int)

    fun current(result: Result, index: Int?): Current? {
        val hit = index?.let { result.hits.getOrNull(it) } ?: return null
        var ordinal = 0
        for (i in 0 until index) if (result.hits[i].utterance == hit.utterance) ordinal++
        return Current(hit.utterance, ordinal)
    }

    /**
     * The range of the [ordinal]-th match in one rendered [text] (word rows may join punctuation differently from the
     * utterance text, so the range is found again in what is shown). Null when the text has fewer matches.
     */
    fun currentRangeInText(text: String, query: String, ordinal: Int): IntRange? =
        if (ordinal < 0) null else occurrences(text, tokens(query)).getOrNull(ordinal)

    /** Null means disabled: no wrap-around at either end. */
    fun prevIndex(current: Int?, total: Int): Int? =
        if (total <= 0 || current == null || current <= 0) null else (current - 1).coerceAtMost(total - 1)

    fun nextIndex(current: Int?, total: Int): Int? = when {
        total <= 0 -> null
        current == null -> 0
        current + 1 >= total -> null
        else -> current + 1
    }
}
