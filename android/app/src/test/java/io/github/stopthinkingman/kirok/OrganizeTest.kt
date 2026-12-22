package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.Phase2Sql
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.db.Tags
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.organize.CollectionFilter
import io.github.stopthinkingman.kirok.data.organize.RecordingSort
import io.github.stopthinkingman.kirok.data.organize.TagOps
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * §6.8 collections / tags / sort (2-4) and the §6.7 delete cascade. The SQL cases run the DAO's own statements
 * ([Phase2Sql]) on a real SQLite database created from `schemas/…/3.json`.
 */
class OrganizeTest {
    private lateinit var db: Connection

    @Before fun setUp() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        db.exec("PRAGMA foreign_keys = ON")
        val schema = Json.parseToJsonElement(File("schemas/io.github.stopthinkingman.kirok.data.db.AppDatabase/3.json").readText()).jsonObject["database"]!!.jsonObject
        for (e in schema["entities"]!!.jsonArray.map { it.jsonObject }) {
            val t = e["tableName"]!!.jsonPrimitive.content
            db.exec(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", t))
        }
    }

    @After fun tearDown() = db.close()

    private fun Connection.exec(sql: String, vararg args: Any?) = prepareStatement(sql.replace(Regex(":[a-zA-Z]+"), "?")).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.execute()
    }
    private fun Connection.longs(sql: String, vararg args: Any?): List<Long> = prepareStatement(sql.replace(Regex(":[a-zA-Z]+"), "?")).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
    }

    private fun insertRecording(id: Long, collection: Long?, deleted: Boolean = false, excluded: Boolean = false, transcript: String? = "t") = db.exec(
        "INSERT INTO recordings (id, mediaUri, displayName, mimeType, source, sizeBytes, durationMs, dateAddedSec, state, autoEligible, " +
            "summaryTemplate, todoCount, diarized, attempts, costMicros, createdAtMs, updatedAtMs, starred, titleEdited, transcriptRev, askExcluded, collectionId, deletedAtMs, transcriptText) " +
            "VALUES (?, ?, 'n', 'audio/mp4', 'VOICE', 1, 1, ?, 'DONE', 1, 'AUTO', 0, 0, 0, 0, 0, 0, 0, 0, 0, ?, ?, ?, ?)",
        id, "content://$id", id, if (excluded) 1 else 0, collection, if (deleted) 1L else null, transcript,
    )

    @Test fun `deleting a collection keeps its recordings (unfiled) and clears folder defaults`() {
        db.exec("INSERT INTO collections (id, name, sortOrder, createdAtMs) VALUES (7, 'A사', 0, 0)")
        insertRecording(1, 7); insertRecording(2, 7); insertRecording(3, null)
        db.exec(
            "INSERT INTO watch_sources (id, kind, mode, displayName, recursive, enabled, cutoffMs, cutoffPreset, autoProcess, approvedListOnly, createdAtMs, defaultCollectionId) " +
                "VALUES (1, 'MEDIASTORE', 'WATCH', 'Call', 1, 1, 0, 'NOW', 1, 0, 0, 7)",
        )
        db.exec(Phase2Sql.UNASSIGN_COLLECTION, 7L)
        db.exec(Phase2Sql.CLEAR_SOURCE_COLLECTION, 7L)
        db.exec(Phase2Sql.DELETE_COLLECTION, 7L)
        assertEquals(listOf(1L, 2L, 3L), db.longs("SELECT id FROM recordings ORDER BY id"))
        assertEquals(emptyList<Long>(), db.longs("SELECT id FROM recordings WHERE collectionId IS NOT NULL"))
        assertEquals(emptyList<Long>(), db.longs("SELECT id FROM watch_sources WHERE defaultCollectionId IS NOT NULL"))
        assertEquals(emptyList<Long>(), db.longs("SELECT id FROM collections"))
    }

    @Test fun `askable never returns deleted, excluded or untranscribed recordings`() {
        insertRecording(1, null); insertRecording(2, null, deleted = true); insertRecording(3, null, excluded = true); insertRecording(4, null, transcript = null)
        assertEquals(listOf(1L), db.longs(Phase2Sql.ASKABLE))
    }

    @Test fun `deleting a recording removes every answer that used its excerpt, with the question, and empty threads`() {
        db.exec("INSERT INTO ask_threads (id, title, scopeJson, createdAtMs, updatedAtMs) VALUES (1, 'q', '{}', 0, 0)")
        // q1/a1 used recordings 10 and 11 (11 not cited); q2/a2 used only 12.
        listOf(Triple(1L, "user", "q1"), Triple(2L, "assistant", "a1"), Triple(3L, "user", "q2"), Triple(4L, "assistant", "a2")).forEach { (id, role, text) ->
            db.exec("INSERT INTO ask_thread_messages (id, threadId, role, text, createdAtMs) VALUES (?, 1, ?, ?, 0)", id, role, text)
        }
        db.exec("INSERT INTO ask_thread_sources (messageId, recordingId, cited) VALUES (2, 10, 1), (2, 11, 0), (4, 12, 1)")
        // RecordingRepository.deleteChildren flow for recording 11 (sent but not cited).
        val answers = db.longs(Phase2Sql.MESSAGES_USING, 11L)
        assertEquals(listOf(2L), answers)
        val questions = answers.flatMap { db.longs(Phase2Sql.QUESTION_BEFORE, 1L, it) }
        assertEquals(listOf(1L), questions)
        db.exec("DELETE FROM ask_thread_messages WHERE id IN (${(answers + questions).joinToString()})")
        db.exec(Phase2Sql.DELETE_EMPTY_THREADS)
        assertEquals(listOf(3L, 4L), db.longs("SELECT id FROM ask_thread_messages ORDER BY id"))
        assertEquals(listOf(12L), db.longs("SELECT recordingId FROM ask_thread_sources")) // cascaded with the message
        assertEquals(listOf(1L), db.longs("SELECT id FROM ask_threads"))
        // Deleting 12 as well empties the thread → the thread goes too.
        val a2 = db.longs(Phase2Sql.MESSAGES_USING, 12L)
        db.exec("DELETE FROM ask_thread_messages WHERE id IN (${(a2 + a2.flatMap { db.longs(Phase2Sql.QUESTION_BEFORE, 1L, it) }).joinToString()})")
        db.exec(Phase2Sql.DELETE_EMPTY_THREADS)
        assertEquals(emptyList<Long>(), db.longs("SELECT id FROM ask_threads"))
    }

    @Test fun `tag merge collapses duplicates and keeps the 10 cap, rename and delete only touch the named tag`() {
        assertEquals("견적\n고객", TagOps.merge("견적서\n견적\n고객", setOf("견적서", "견적"), "견적"))
        val ten = (1..10).joinToString("\n") { "t$it" }
        assertEquals(10, Tags.parse(TagOps.rename(ten, "t1", "새태그")).size)
        assertEquals("a\nb", TagOps.rename("a\nb", "zz", "q")) // untouched
        assertEquals("b", TagOps.delete("a\nb", "a"))
        assertEquals(null, TagOps.delete("a", "a"))
        assertEquals("#x 제거", TagOps.rename("old", "old", "#x 제거").let { Tags.parse(it).single().let { t -> "#$t" } })
        assertEquals(listOf("a" to 3, "b" to 2, "c" to 1), TagOps.counts(listOf("a\nb", "a\nb\nc", "a", null)))
    }

    @Test fun `after a merge the tag filter matches exactly the merged set`() {
        val rows = listOf("견적서", "견적", "고객\n견적서", "기타").map { TagOps.merge(it, setOf("견적서", "견적"), "견적") }
        assertEquals(3, rows.count { "견적" in Tags.parse(it) })
        assertTrue(rows.none { "견적서" in Tags.parse(it) })
    }

    private fun r(id: Long, title: String?, durMs: Long, at: Long, collection: Long? = null) = RecordingListItem(
        id = id, mediaUri = "m$id", displayName = "d$id", source = RecordingSource.VOICE, durationMs = durMs, dateAddedSec = at / 1000,
        recordedAtMs = at, type = null, state = RecordingState.DONE, stateReason = null, autoEligible = true, title = title,
        counterpart = null, summaryFirstLine = null, todoCount = 0, starred = false, starredAtMs = null, tags = null,
        collectionId = collection, hasNote = false,
    )

    @Test fun `sort options and collection filter`() {
        val rows = listOf(r(1, "다", 10, 3000), r(2, "가", 30, 1000, collection = 5), r(3, "나", 20, 2000))
        fun ids(s: RecordingSort) = rows.sortedWith(s.comparator { it.recordedAtMs!! }).map { it.id }
        assertEquals(listOf(1L, 3L, 2L), ids(RecordingSort.NEWEST))
        assertEquals(listOf(2L, 3L, 1L), ids(RecordingSort.OLDEST))
        assertEquals(listOf(2L, 3L, 1L), ids(RecordingSort.LONGEST))
        assertEquals(listOf(2L, 3L, 1L), ids(RecordingSort.TITLE))
        assertEquals(RecordingSort.NEWEST, RecordingSort.of("bogus"))
        assertEquals(listOf(2L), rows.filter(CollectionFilter.Of(5)::matches).map { it.id })
        assertEquals(listOf(1L, 3L), rows.filter(CollectionFilter.Unfiled::matches).map { it.id })
        assertEquals(3, rows.filter(CollectionFilter.All::matches).size)
    }
}
