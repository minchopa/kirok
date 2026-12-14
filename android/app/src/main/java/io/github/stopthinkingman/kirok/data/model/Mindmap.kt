package io.github.stopthinkingman.kirok.data.model

import kotlinx.serialization.Serializable

/**
 * One node of a mind map. [t] is an optional `mm:ss` / `h:mm:ss` timestamp of the first mention,
 * validated against the recording length before it is kept (see [SummaryParser.parseMindmap]).
 */
@Serializable
data class MindNode(
    val label: String,
    val children: List<MindNode> = emptyList(),
    val t: String? = null,
) {
    /** Total node count including this one. */
    val size: Int get() = 1 + children.sumOf { it.size }

    val depth: Int get() = 1 + (children.maxOfOrNull { it.depth } ?: 0)
}

object Timestamps {
    private val MMSS = Regex("^(\\d{1,3}):(\\d{2})$")
    private val HMMSS = Regex("^(\\d{1,2}):(\\d{2}):(\\d{2})$")

    /** Parses `mm:ss` or `h:mm:ss` (optionally wrapped in brackets) into milliseconds, or null. */
    fun parseMs(raw: String?): Long? {
        val s = raw?.trim()?.removePrefix("[")?.removeSuffix("]")?.trim() ?: return null
        HMMSS.matchEntire(s)?.let { m ->
            val (h, mi, se) = m.destructured
            if (mi.toInt() >= 60 || se.toInt() >= 60) return null
            return (h.toLong() * 3600 + mi.toLong() * 60 + se.toLong()) * 1000
        }
        MMSS.matchEntire(s)?.let { m ->
            val (mi, se) = m.destructured
            if (se.toInt() >= 60) return null
            return (mi.toLong() * 60 + se.toLong()) * 1000
        }
        return null
    }

    /** Valid timestamp within the recording (when its length is known). */
    fun validWithin(raw: String?, durationMs: Long?): Long? {
        val ms = parseMs(raw) ?: return null
        if (durationMs != null && durationMs > 0 && ms > durationMs) return null
        return ms
    }
}
