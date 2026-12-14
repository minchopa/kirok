package io.github.stopthinkingman.kirok.data.glossary

import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.network.bridge.GlossaryWire

/** A find & replace suggestion from the glossary (§6.6): never applied automatically. */
data class GlossarySuggestion(val misheard: String, val term: String, val count: Int)

/** Pure glossary rules (V3_PLAUD_PLAN.md §6.6). */
object GlossaryRules {
    const val MAX_TERMS = 1000
    const val MAX_BRIDGE = 200
    const val MAX_TERM = 60
    const val MAX_NOTE = 60
    const val MAX_MISHEARD = 5

    fun misheard(t: GlossaryTermEntity): List<String> =
        t.misheard?.split('\n', ',')?.map { it.trim() }?.filter { it.isNotEmpty() && it != t.term }?.distinct().orEmpty()

    /** Newline separated storage form; null when empty. */
    fun encodeMisheard(items: List<String>, term: String): String? =
        items.map { it.trim() }.filter { it.isNotEmpty() && it != term.trim() }.distinct().take(MAX_MISHEARD)
            .joinToString("\n").ifEmpty { null }

    fun clean(term: String, misheard: List<String>, note: String?, pinned: Boolean, id: Long = 0, createdAtMs: Long = System.currentTimeMillis()): GlossaryTermEntity? {
        val t = term.trim().take(MAX_TERM)
        if (t.isEmpty()) return null
        return GlossaryTermEntity(
            id = id, term = t, misheard = encodeMisheard(misheard, t),
            note = note?.trim()?.take(MAX_NOTE)?.ifEmpty { null }, pinned = pinned, createdAtMs = createdAtMs,
        )
    }

    /**
     * Bulk paste / text import. One term per line: `용어`, `용어 | 잘못 들리는 표기, 표기2 | 설명`, or
     * `용어 = 표기, 표기2` (misheard only). Blank lines and `#` comments are skipped; the first occurrence of a term wins.
     */
    fun parseLines(text: String): List<GlossaryTermEntity> {
        val out = LinkedHashMap<String, GlossaryTermEntity>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = if ('|' in line) line.split('|') else if ('=' in line) line.split('=', limit = 2) else listOf(line)
            val term = parts[0].trim()
            val mis = parts.getOrNull(1)?.split(',', '，')?.map { it.trim() }.orEmpty()
            val note = parts.getOrNull(2)?.trim()
            val e = clean(term, mis, note, pinned = false) ?: continue
            out.putIfAbsent(e.term, e)
        }
        return out.values.toList()
    }

    /** Text export, the same format [parseLines] reads back. */
    fun exportText(terms: List<GlossaryTermEntity>): String = terms.joinToString("\n") { t ->
        val mis = misheard(t)
        when {
            t.note != null -> "${t.term} | ${mis.joinToString(", ")} | ${t.note}"
            mis.isNotEmpty() -> "${t.term} | ${mis.joinToString(", ")}"
            else -> t.term
        }
    } + if (terms.isEmpty()) "" else "\n"

    /** How many of [incoming] can be added without passing [MAX_TERMS] (existing terms are never cut). */
    fun room(existing: Int, incoming: Int): Int = (MAX_TERMS - existing).coerceAtLeast(0).coerceAtMost(incoming)

    /**
     * Glossary sent to the bridge (§6.6): pinned terms first, then terms whose `term` or a mis-hearing actually appears
     * in [transcript]; at most [MAX_BRIDGE]. Order is deterministic (it is part of the request key).
     */
    fun forBridge(terms: List<GlossaryTermEntity>, transcript: String, max: Int = MAX_BRIDGE): List<GlossaryWire> {
        val hay = transcript.lowercase()
        fun occurs(t: GlossaryTermEntity) = (listOf(t.term) + misheard(t)).any { it.isNotBlank() && hay.contains(it.lowercase()) }
        val sorted = terms.sortedWith(compareBy({ it.term }, { it.id }))
        val pinned = sorted.filter { it.pinned }
        val used = sorted.filter { !it.pinned && occurs(it) }
        return (pinned + used).take(max).map { t ->
            GlossaryWire(t.term.take(MAX_TERM), misheard(t).take(MAX_MISHEARD).map { it.take(MAX_TERM) }.takeIf { it.isNotEmpty() }, t.note?.take(MAX_NOTE))
        }
    }

    /** Gemini `custom_vocabulary`: terms only, pinned first (the transcriber merges the call counterpart in front). */
    fun vocabulary(terms: List<GlossaryTermEntity>): List<String> =
        terms.sortedWith(compareBy({ !it.pinned }, { it.createdAtMs }, { it.id })).map { it.term }

    /** Find & replace suggestions: mis-hearings that occur in the transcript, most frequent first. */
    fun suggestions(terms: List<GlossaryTermEntity>, utteranceTexts: List<String>): List<GlossarySuggestion> {
        val out = mutableListOf<GlossarySuggestion>()
        for (t in terms) for (m in misheard(t)) {
            val re = Regex(Regex.escape(m), RegexOption.IGNORE_CASE)
            val n = utteranceTexts.sumOf { re.findAll(it).count() }
            if (n > 0) out += GlossarySuggestion(m, t.term, n)
        }
        return out.sortedWith(compareBy({ -it.count }, { it.misheard }))
    }

    /** v2 DataStore vocabulary → rows (§7.3 ③). Everything moves, even past 500; only adding is blocked afterwards. */
    fun fromVocabulary(words: List<String>, now: Long): List<GlossaryTermEntity> =
        words.map { it.trim().take(MAX_TERM) }.filter { it.isNotEmpty() }.distinct()
            .mapIndexed { i, w -> GlossaryTermEntity(term = w, createdAtMs = now + i) }
}
