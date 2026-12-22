package io.github.stopthinkingman.kirok.data.search

/** Builds the derived `recordings.searchExtra` text (non-primary summaries, moments, photo text, aliases, tags). */
object SearchExtraBuilder {
    const val MAX_CHARS = 20_000

    fun build(
        otherSummaries: List<String>,
        moments: List<Pair<String?, String?>> /* text, photoText */,
        aliases: List<String>,
        tags: List<String>,
    ): String? {
        val seen = HashSet<String>()
        val items = mutableListOf<String>()
        fun add(raw: String?) {
            val s = raw?.trim().orEmpty()
            if (s.isNotEmpty() && seen.add(s)) items += s
        }
        // Order: speaker names → tags → moment text → photo text → other (non-primary) summaries.
        aliases.forEach(::add)
        tags.forEach(::add)
        moments.forEach { add(it.first) }
        moments.forEach { add(it.second) }
        otherSummaries.forEach(::add)
        if (items.isEmpty()) return null
        return items.joinToString("\n").take(MAX_CHARS).takeIf { it.isNotEmpty() }
    }
}
