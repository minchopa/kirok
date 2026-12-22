package io.github.stopthinkingman.kirok.data.search

import io.github.stopthinkingman.kirok.data.db.ListSql

enum class SearchField(val labelKo: String) {
    ALL("전체"), TITLE("제목"), TRANSCRIPT("전사"), SUMMARY("요약"), NOTE("메모"),
}

/** Pure LIKE query builder for home search (tokens AND, target columns OR, all user text bound as args). */
object SearchQuery {
    const val MAX_TOKENS = 6
    const val LIMIT = 200

    fun tokens(input: String): List<String> =
        input.split(Regex("\\s+")).asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .map { it.take(40) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_TOKENS)
            .toList()

    data class Built(val sql: String, val args: List<Any>)

    private fun columns(field: SearchField): List<String> = when (field) {
        SearchField.ALL -> listOf("title", "displayName", "counterpart", "transcriptText", "summaryText", "userNote", "searchExtra")
        SearchField.TITLE -> listOf("title", "displayName", "counterpart")
        SearchField.TRANSCRIPT -> listOf("transcriptText")
        SearchField.SUMMARY -> listOf("summaryText")
        SearchField.NOTE -> listOf("userNote", "searchExtra")
    }

    private fun escapeLike(token: String): String = buildString(token.length) {
        for (c in token) when (c) {
            '\\' -> append("\\\\")
            '%' -> append("\\%")
            '_' -> append("\\_")
            else -> append(c)
        }
    }

    fun build(input: String, field: SearchField): Built? {
        val toks = tokens(input)
        if (toks.isEmpty()) return null
        val cols = columns(field)
        val conditions = toks.map { token ->
            val pattern = "%${escapeLike(token)}%"
            "(" + cols.joinToString(" OR ") { "$it LIKE ? ESCAPE '\\'" } + ")" to pattern
        }
        val sql = "SELECT ${ListSql.COLUMNS} FROM recordings WHERE deletedAtMs IS NULL AND (" +
            conditions.joinToString(" AND ") { it.first } + ") ORDER BY dateAddedSec DESC LIMIT $LIMIT"
        val args = ArrayList<Any>(toks.size * cols.size)
        conditions.forEach { (_, pattern) -> repeat(cols.size) { args += pattern } }
        return Built(sql, args)
    }
}
