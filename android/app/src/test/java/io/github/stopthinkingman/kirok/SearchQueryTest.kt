package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.ListSql
import io.github.stopthinkingman.kirok.data.search.SearchField
import io.github.stopthinkingman.kirok.data.search.SearchQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {
    @Test fun tokensTrimLowercaseDedupCapLengthAndCount() {
        val long = "가".repeat(50)
        assertEquals(listOf("회의", "견적", long.take(40)), SearchQuery.tokens("  회의   견적 회의 ${long}  "))
        assertEquals((1..6).map { "t$it" }, SearchQuery.tokens((1..8).joinToString(" ") { "T$it" }))
        assertEquals(emptyList<String>(), SearchQuery.tokens("   "))
        assertNull(SearchQuery.build("   ", SearchField.ALL))
    }

    @Test fun eachFieldUsesOnlyItsFixedColumns() {
        val fields = mapOf(
            SearchField.ALL to setOf("title", "displayName", "counterpart", "transcriptText", "summaryText", "userNote", "searchExtra"),
            SearchField.TITLE to setOf("title", "displayName", "counterpart"),
            SearchField.TRANSCRIPT to setOf("transcriptText"),
            SearchField.SUMMARY to setOf("summaryText"),
            SearchField.NOTE to setOf("userNote", "searchExtra"),
        )
        for ((field, cols) in fields) {
            val built = SearchQuery.build("회의 견적", field)!!
            assertTrue(built.sql.startsWith("SELECT ${ListSql.COLUMNS} FROM recordings WHERE "))
            assertTrue(built.sql.contains("deletedAtMs IS NULL"))
            assertTrue(built.sql.contains("ORDER BY dateAddedSec DESC LIMIT 200"))
            assertFalse("user token leaked into SQL: ${built.sql}", built.sql.contains("회의") || built.sql.contains("견적"))
            val names = Regex("""\b(title|displayName|counterpart|transcriptText|summaryText|userNote|searchExtra)\b""").findAll(built.sql.substringAfter(" WHERE ")).map { it.value }.toSet()
            assertEquals("$field columns", cols, names)
            assertEquals(2 * cols.size, built.args.size)
            assertEquals(2 * cols.size, built.sql.split("LIKE ? ESCAPE '\\'").size - 1)
            assertTrue(built.args.all { it is String && it.startsWith("%") && it.endsWith("%") })
        }
    }

    @Test fun specialCharactersAreEscapedInArgsNeverSql() {
        val tokens = listOf("%", "_", "\\", "'", "*", "회의")
        val built = SearchQuery.build(tokens.joinToString(" "), SearchField.ALL)!!
        val escaped = listOf("\\%", "\\_", "\\\\", "'", "*", "회의")
        for (token in tokens.filter { it != "\\" && it != "'" && it != "*" }) assertFalse("token $token in SQL", built.sql.contains(token))
        assertEquals(6 * 7, built.sql.split("ESCAPE '\\'").size - 1)
        for (token in escaped) assertTrue("missing $token", built.args.contains("%$token%"))
        // Single-character tokens use the same LIKE rule.
        val one = SearchQuery.build("가", SearchField.TITLE)!!
        assertEquals(listOf("%가%", "%가%", "%가%"), one.args)
        assertTrue(one.sql.contains("LIMIT 200"))
    }
}
