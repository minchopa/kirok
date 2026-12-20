package io.github.stopthinkingman.kirok.data.moments

/** Pure moment classification and navigation rules (moments has no kind column: the fields decide). */
object MomentRules {
    enum class Kind { MARK, MEMO, PHOTO }
    enum class Filter { ALL, MARK, MEMO, PHOTO }

    fun kind(text: String?, photoPath: String?): Kind = when {
        photoPath != null -> Kind.PHOTO
        !text.isNullOrBlank() -> Kind.MEMO
        else -> Kind.MARK
    }

    fun counts(kinds: List<Kind>): Map<Filter, Int> {
        val byKind = kinds.groupingBy { it }.eachCount()
        return mapOf(
            Filter.ALL to kinds.size,
            Filter.MARK to (byKind[Kind.MARK] ?: 0),
            Filter.MEMO to (byKind[Kind.MEMO] ?: 0),
            Filter.PHOTO to (byKind[Kind.PHOTO] ?: 0),
        )
    }

    /**
     * "직접 작성" header counts: [memo] = memo moments + whole-recording note (0/1), [mark] = bookmark/photo
     * moments. Total moments (card/player/sheet) stay [counts]`[Filter.ALL]` = kinds.size.
     */
    data class DirectCounts(val memo: Int, val mark: Int)

    fun directCounts(kinds: List<Kind>, hasNote: Boolean): DirectCounts {
        val c = counts(kinds)
        return DirectCounts(
            memo = (if (hasNote) 1 else 0) + (c[Filter.MEMO] ?: 0),
            mark = (c[Filter.MARK] ?: 0) + (c[Filter.PHOTO] ?: 0),
        )
    }

    /** First non-blank line of the memo, else of the photo text; whitespace collapsed and cut at 80 chars. */
    fun firstLine(text: String?, photoText: String?): String? {
        val line = sequenceOf(text, photoText)
            .mapNotNull { s -> s?.lineSequence()?.map(String::trim)?.firstOrNull(String::isNotEmpty) }
            .firstOrNull() ?: return null
        val clean = line.replace(Regex("\\s+"), " ")
        return if (clean.length <= MAX_FIRST_LINE) clean else clean.take(MAX_FIRST_LINE - 1) + "…"
    }

    const val MAX_FIRST_LINE = 80

    /**
     * Index of the last moment at or before [positionMs], or -1 when the position is before the first moment.
     * With an explicit [currentIndex] (sheet navigation) duplicate 0 ms-like timestamps stay individually reachable.
     */
    private fun current(times: List<Long>, positionMs: Long, currentIndex: Int?): Int =
        currentIndex?.takeIf { it in times.indices } ?: times.indexOfLast { it <= positionMs }

    /** Previous list item (adjacent moments even within milliseconds are not skipped). */
    fun prevIndex(times: List<Long>, positionMs: Long, currentIndex: Int? = null): Int? {
        if (times.isEmpty()) return null
        return (current(times, positionMs, currentIndex) - 1).takeIf { it >= 0 }
    }

    /** Next list item (duplicate timestamps included when an explicit navigation index is supplied). */
    fun nextIndex(times: List<Long>, positionMs: Long, currentIndex: Int? = null): Int? {
        if (times.isEmpty()) return null
        val n = current(times, positionMs, currentIndex) + 1
        return n.takeIf { it in times.indices }
    }

    /** Last utterance starting at or before [tMs] (binary search), or null when none. */
    fun utteranceIndexAt(starts: List<Long>, tMs: Long): Int? {
        if (starts.isEmpty()) return null
        var lo = 0
        var hi = starts.lastIndex
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= tMs) { found = mid; lo = mid + 1 } else hi = mid - 1
        }
        return found.takeIf { it >= 0 }
    }
}
