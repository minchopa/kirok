package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.db.ListSql
import io.github.stopthinkingman.kirok.data.db.RecordingListItem
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.search.SearchField
import io.github.stopthinkingman.kirok.data.search.SearchQuery
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Real SQLite (v5 schema) LIKE search: substring/prefix, AND, extra fields, deleted rows, field filters and speed. */
class SearchDbTest {
    private lateinit var db: BackupTestDb

    @Before fun setUp() { db = BackupTestDb() }
    @After fun tearDown() { db.close() }

    private fun search(input: String, field: SearchField = SearchField.ALL): List<Long> {
        val b = SearchQuery.build(input, field) ?: return emptyList()
        return db.query(b.sql, b.args).map { (it["id"] as Number).toLong() }
    }

    private fun insert(id: Long, deleted: Long? = null): BackupTestDb {
        recording(db, id, deleted = deleted, transcript = null)
        db.exec(
            "UPDATE recordings SET title = NULL, displayName = '음성 $id', counterpart = NULL, transcriptText = NULL, " +
                "summaryText = NULL, userNote = NULL, searchExtra = NULL WHERE id = ?",
            listOf(id),
        )
        return db
    }

    @Test fun middleSubstringPrefixAndAndTokens() {
        insert(1); insert(2); insert(3, deleted = 5_000L)
        db.exec("UPDATE recordings SET title = '견적서 회의', transcriptText = '오늘 견적서를 확인합니다' WHERE id = 1")
        db.exec("UPDATE recordings SET transcriptText = '견적서 납기일은 내일입니다' WHERE id = 2")
        db.exec("UPDATE recordings SET transcriptText = '견적서 삭제된 행' WHERE id = 3")
        assertEquals(listOf(1L, 2L), search("적서")) // word-middle substring, deleted #3 excluded
        assertEquals(listOf(1L, 2L), search("견적")) // prefix
        assertEquals(listOf(1L), search("견적서 확인")) // tokens AND (across columns too)
        assertEquals(listOf(2L), search("견적서 납기일"))
        assertEquals(emptyList<Long>(), search("확인 납기일"))
    }

    @Test fun searchExtraFieldsAreFoundByAllAndNote() {
        insert(10)
        db.exec(
            "UPDATE recordings SET searchExtra = ? WHERE id = 10",
            listOf("표시메모\n사진글자\n화자별명\n업무태그\n다른요약본문"),
        )
        for (token in listOf("표시메모", "사진글자", "화자별명", "업무태그", "다른요약본문")) {
            assertEquals("ALL $token", listOf(10L), search(token, SearchField.ALL))
            assertEquals("NOTE $token", listOf(10L), search(token, SearchField.NOTE))
            assertEquals("TITLE $token", emptyList<Long>(), search(token, SearchField.TITLE))
            assertEquals("TRANSCRIPT $token", emptyList<Long>(), search(token, SearchField.TRANSCRIPT))
            assertEquals("SUMMARY $token", emptyList<Long>(), search(token, SearchField.SUMMARY))
        }
        // substring in the extra column also matches
        assertEquals(listOf(10L), search("사진글", SearchField.NOTE))
    }

    @Test fun fieldFiltersNeverMatchAnotherColumn() {
        insert(21)
        db.exec(
            "UPDATE recordings SET title = '제목토큰', displayName = '이름토큰', counterpart = '상대토큰', transcriptText = '전사토큰', " +
                "summaryText = '요약토큰', userNote = '메모토큰', searchExtra = '추가토큰' WHERE id = 21",
        )
        assertEquals(listOf(21L), search("제목토큰", SearchField.TITLE))
        assertEquals(listOf(21L), search("이름토큰", SearchField.TITLE))
        assertEquals(listOf(21L), search("상대토큰", SearchField.TITLE))
        assertEquals(emptyList<Long>(), search("전사토큰", SearchField.TITLE))
        assertEquals(listOf(21L), search("전사토큰", SearchField.TRANSCRIPT))
        assertEquals(emptyList<Long>(), search("제목토큰", SearchField.TRANSCRIPT))
        assertEquals(listOf(21L), search("요약토큰", SearchField.SUMMARY))
        assertEquals(emptyList<Long>(), search("추가토큰", SearchField.SUMMARY))
        assertEquals(listOf(21L), search("메모토큰", SearchField.NOTE))
        assertEquals(listOf(21L), search("추가토큰", SearchField.NOTE))
        assertEquals(emptyList<Long>(), search("요약토큰", SearchField.NOTE))
        assertEquals(listOf(21L), search("제목토큰", SearchField.ALL))
        assertEquals(listOf(21L), search("추가토큰", SearchField.ALL))
    }

    @Test fun likeSpecialCharactersAreMatchedLiterally() {
        insert(30); insert(31)
        db.exec("UPDATE recordings SET userNote = ? WHERE id = 30", listOf("할인 50% 적용_완료\\끝 '인용' *별표"))
        db.exec("UPDATE recordings SET userNote = '할인 50퍼센트 적용완료 끝 인용 별표' WHERE id = 31")
        assertEquals(listOf(30L), search("%", SearchField.NOTE))
        assertEquals(listOf(30L), search("_", SearchField.NOTE))
        assertEquals(listOf(30L), search("\\", SearchField.NOTE))
        assertEquals(listOf(30L), search("'인용'", SearchField.NOTE))
        assertEquals(listOf(30L), search("*", SearchField.NOTE))
        assertEquals(listOf(30L), search("50% 적용_완료\\끝", SearchField.NOTE))
        assertEquals(listOf(30L), search("50% 적용", SearchField.NOTE))
    }

    @Test fun speedOnThreeHundredThirtyThousandCharRecordings() {
        val token = "적서"
        val words = List(3749) { TranscriptWord("가나다라마바사", it * 100L, it * 100L + 80L, "spk") } +
            TranscriptWord(token, 3749 * 100L, 3749 * 100L + 80L, "spk")
        val text = words.joinToString(" ") { it.text } // ~30,000 chars, target token only at the end
        assertTrue("synthetic transcript length=${text.length}", text.length in 29_900..30_100)
        val transcriptJson = Json.encodeToString(Transcript.serializer(), Transcript(text = text, words = words, diarized = true))
        db.tx {
            for (i in 1..300) {
                recording(db, i.toLong(), transcript = text)
                db.exec("UPDATE recordings SET transcriptJson = ? WHERE id = ?", listOf(transcriptJson, i.toLong()))
            }
        }
        val built = SearchQuery.build(token, SearchField.ALL)!!
        assertTrue(built.sql.startsWith("SELECT ${ListSql.COLUMNS} FROM recordings"))
        assertEquals(200, db.query(built.sql, built.args).size)
        val idSql = built.sql.replace("SELECT ${ListSql.COLUMNS} FROM recordings", "SELECT id FROM recordings")
        assertFalse(idSql == built.sql)
        fun median(ns: List<Long>): Double = ns.sorted()[ns.size / 2] / 1_000_000.0
        val idTimes = mutableListOf<Long>()
        repeat(5) {
            val t0 = System.nanoTime()
            val rows = db.query(idSql, built.args)
            idTimes += System.nanoTime() - t0
            assertEquals(200, rows.size)
        }
        val allTimes = mutableListOf<Long>()
        repeat(5) {
            val t0 = System.nanoTime()
            val rows = db.query(built.sql, built.args)
            allTimes += System.nanoTime() - t0
            assertEquals(200, rows.size)
        }
        val idMedian = median(idTimes)
        val allMedian = median(allTimes)
        println("SearchDbTest perf: rows=300 chars=${text.length} idSelectMedianMs=$idMedian fullSelectMedianMs=$allMedian")
        assertTrue("SELECT id median ${idMedian}ms > 300ms", idMedian <= 300.0)
    }

    @Test fun listQueriesReturnTheProjectionWithoutBodies() {
        insert(1); insert(2); insert(3, deleted = 5_000L)
        db.exec("UPDATE recordings SET title = '견적', userNote = '메모', transcriptText = '긴 전사 본문', dateAddedSec = 10 WHERE id = 1")
        db.exec("UPDATE recordings SET userNote = ' ', transcriptText = '긴 전사', dateAddedSec = 20 WHERE id = 2")
        val fields = RecordingListItem::class.java.declaredFields.map { it.name }.filterNot { it.startsWith("$") }.toSet()
        val built = SearchQuery.build("전사", SearchField.ALL)!!
        for (rows in listOf(db.query(ListSql.ALL), db.query(built.sql, built.args))) {
            assertEquals(listOf(2L, 1L), rows.map { (it["id"] as Number).toLong() })
            rows.forEach { assertEquals(fields, it.keys) }
            assertEquals(listOf(0L, 1L), rows.map { (it["hasNote"] as Number).toLong() })
        }
        for (body in listOf("transcriptJson", "transcriptText", "summaryJson", "summaryText", "searchExtra")) assertFalse(body in fields)
    }
}
