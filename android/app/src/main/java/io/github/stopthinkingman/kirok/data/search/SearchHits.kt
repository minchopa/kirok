package io.github.stopthinkingman.kirok.data.search

enum class HitField { TITLE, TRANSCRIPT, SUMMARY, NOTE, MOMENT, SPEAKER_TAG }

data class SearchHit(
    val field: HitField,
    val snippet: String,
    val ranges: List<IntRange>,
    val tMs: Long?,
    val moreCount: Int,
)

/** Pure priority/snippet logic for home search result rows. */
object SearchHits {
    const val CONTEXT = 30

    fun matchRanges(text: String, tokens: List<String>): List<IntRange> {
        if (text.isEmpty()) return emptyList()
        val lower = text.lowercase()
        val found = mutableListOf<IntRange>()
        for (raw in tokens) {
            val token = raw.trim().lowercase()
            if (token.isEmpty()) continue
            var from = 0
            while (from <= lower.length) {
                val at = lower.indexOf(token, from)
                if (at < 0) break
                found += at until (at + token.length)
                from = at + 1
            }
        }
        if (found.isEmpty()) return emptyList()
        found.sortWith(compareBy({ it.first }, { it.last }))
        val merged = mutableListOf<IntRange>()
        for (r in found) {
            val last = merged.lastOrNull()
            if (last != null && r.first <= last.last) merged[merged.lastIndex] = last.first..maxOf(last.last, r.last)
            else merged += r
        }
        return merged
    }

    private fun singleLine(text: String): String = buildString(text.length) {
        for (c in text) append(if (c == '\n' || c == '\r') ' ' else c)
    }

    private data class Snippet(val text: String, val ranges: List<IntRange>)

    private fun snippet(text: String, ranges: List<IntRange>): Snippet {
        val first = ranges.firstOrNull() ?: return Snippet(text, emptyList())
        val start = (first.first - CONTEXT).coerceAtLeast(0)
        val end = (first.last + 1 + CONTEXT).coerceAtMost(text.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < text.length) "…" else ""
        val shift = prefix.length - start
        val local = ranges.mapNotNull { r ->
            val s = maxOf(r.first, start)
            val e = minOf(r.last, end - 1)
            if (s <= e) (s + shift)..(e + shift) else null
        }
        return Snippet(prefix + text.substring(start, end) + suffix, local)
    }

    private fun normalizedTokens(tokens: List<String>): List<String> =
        tokens.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    private fun containsAny(text: String, tokens: List<String>): Boolean =
        tokens.any { text.contains(it, ignoreCase = true) }

    private fun containsAll(text: String, tokens: List<String>): Boolean =
        tokens.all { text.contains(it, ignoreCase = true) }

    private fun fieldHit(field: HitField, raw: String?, tokens: List<String>): SearchHit? {
        if (raw.isNullOrEmpty()) return null
        val text = singleLine(raw)
        val ranges = matchRanges(text, tokens)
        if (ranges.isEmpty()) return null
        val sn = snippet(text, ranges)
        return SearchHit(field, sn.text, sn.ranges, null, 0)
    }

    fun find(
        tokens: List<String>,
        title: String?,
        displayName: String?,
        counterpart: String?,
        utterances: List<Pair<Long, String>> /* startMs, text */,
        timed: Boolean,
        summary: String?,
        note: String?,
        extra: String?,
    ): SearchHit? {
        val toks = normalizedTokens(tokens)
        if (toks.isEmpty()) return null

        // 1. Transcript: prefer the first utterance containing every token, else the first with any token.
        val lines = utterances.map { it.first to singleLine(it.second) }
        val matching = lines.mapIndexedNotNull { i, (_, text) -> i.takeIf { containsAny(text, toks) } }
        if (matching.isNotEmpty()) {
            val chosen = matching.firstOrNull { containsAll(lines[it].second, toks) } ?: matching.first()
            val text = lines[chosen].second
            val sn = snippet(text, matchRanges(text, toks))
            return SearchHit(
                HitField.TRANSCRIPT, sn.text, sn.ranges,
                tMs = if (timed) utterances[chosen].first else null,
                moreCount = (matching.size - 1).coerceAtLeast(0),
            )
        }

        // 2. Primary summary → 3. User note → 4. searchExtra (moments/photo/aliases/tags/non-primary summaries)
        fieldHit(HitField.SUMMARY, summary, toks)?.let { return it }
        fieldHit(HitField.NOTE, note, toks)?.let { return it }
        fieldHit(HitField.MOMENT, extra, toks)?.let { return it }

        // 5. Title / display name / call counterpart: no snippet when only these match.
        val titleText = listOfNotNull(title, displayName, counterpart).joinToString("\n")
        if (titleText.isNotEmpty() && matchRanges(singleLine(titleText), toks).isNotEmpty()) {
            return SearchHit(HitField.TITLE, "", emptyList(), null, 0)
        }
        return null
    }
}
