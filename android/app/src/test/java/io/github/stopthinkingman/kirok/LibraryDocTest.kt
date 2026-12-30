package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.db.TranscriptEditEntity
import io.github.stopthinkingman.kirok.data.library.DocInput
import io.github.stopthinkingman.kirok.data.library.DocMarks
import io.github.stopthinkingman.kirok.data.library.DocTodo
import io.github.stopthinkingman.kirok.data.library.LibraryDoc
import io.github.stopthinkingman.kirok.data.library.LibraryDocs
import io.github.stopthinkingman.kirok.data.model.CallSection
import io.github.stopthinkingman.kirok.data.model.MeetingSection
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryEvent
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Made-up recordings for the web library and the readable files. */
object DocSamples {
    val seoul: ZoneId = ZoneId.of("Asia/Seoul")
    const val DEVICE = "0123456789abcdef0123456789abcdef"

    val meeting = SummaryResult(
        "주간 회의", RecordingType.MEETING, "예산을 정했다.\n다음 주에 다시 본다.", listOf("예산"),
        meeting = MeetingSection(listOf("예산"), listOf("그대로 간다"), listOf("보고서 쓰기 (담당: 하늘, 기한: 금요일)", "자료 모으기"), listOf("장소")),
        events = listOf(SummaryEvent("점검", "2026-12-30", "15:00", "16:00", said = "수요일 세 시", note = "3층")),
    )

    fun recording(id: Long = 1, title: String? = "주간 회의", sha: String? = "%064x".format(id)) = RecordingEntity(
        id = id, mediaUri = "content://media/external/audio/media/$id", displayName = "Voice $id.m4a", source = RecordingSource.VOICE,
        sizeBytes = 10, durationMs = 60_000, dateAddedSec = 1_798_435_800, audioSha256 = sha, recordedAtMs = 1_798_435_800_000, state = RecordingState.DONE,
        title = title, titleEdited = false, type = RecordingType.MEETING, tags = "업무\n예산", userNote = "메모 한 줄",
        transcriptJson = json(Transcript("", listOf(
            TranscriptWord("안녕하세요", 0, 1000, "speaker_1"), TranscriptWord("반갑습니다", 1500, 2500, "speaker_2"), TranscriptWord("시작할까요", 3000, 5000, "speaker_1"),
        ), true)),
    )

    fun json(t: Transcript) = Json.encodeToString(Transcript.serializer(), t)

    fun summary(r: SummaryResult, key: String = "builtin:meeting", primary: Boolean = true, checks: Set<String> = emptySet(), id: Long = 1) = SummaryEntity(
        id = id, recordingId = 1, templateKey = key, templateName = r.type.labelKo, templateHash = "", type = r.type.wire, state = "DONE",
        resultJson = Json.encodeToString(SummaryResult.serializer(), r), isPrimary = primary, createdAtMs = id, updatedAtMs = 0,
        todoStateJson = checks.takeIf { it.isNotEmpty() }?.joinToString(",", "[", "]") { "\"$it\"" },
    )

    fun doc(title: String = "주간 회의", r: SummaryResult = meeting, rec: RecordingEntity = recording(title = title)) =
        LibraryDocs.build(DocInput(rec, listOf(summary(r)), deviceId = DEVICE), seoul)
}

class LibraryDocTest {
    private fun build(i: DocInput) = LibraryDocs.build(i, DocSamples.seoul)

    @Test fun showsWhatTheAppShows() {
        val done = LibraryDocs.todoKey("액션 아이템", "자료 모으기")
        val d = build(DocInput(
            DocSamples.recording(), listOf(DocSamples.summary(DocSamples.meeting, checks = setOf(done))), mapOf("speaker_2" to "하늘"),
            listOf(TranscriptEditEntity(1, 1, "반가워요")), folder = "업무", deviceId = DocSamples.DEVICE,
        ))
        assertEquals("%064x".format(1).take(32), d.uid)
        assertEquals("2026-12-28T14:30:00+09:00", d.recordedAt)
        assertEquals(listOf("화자 1", "하늘", "화자 1"), d.transcript.map { it.speaker })
        assertEquals("반가워요", d.transcript[1].text)
        assertEquals(listOf(3000L, 1000L), d.speakers.map { it.ms })
        val s = d.summaries.single()
        assertEquals(listOf("안건", "결정 사항", "미결 사항", "키워드"), s.sections.map { it.heading })
        val report = LibraryDocs.todoId("builtin:meeting", LibraryDocs.todoKey("액션 아이템", "보고서 쓰기 (담당: 하늘, 기한: 금요일)"))
        val gather = LibraryDocs.todoId("builtin:meeting", done)
        assertEquals(listOf(DocTodo("보고서 쓰기", "하늘", "금요일", id = report), DocTodo("자료 모으기", done = true, id = gather)), s.todos)
        // The bridge takes 64 hex digits, and the same text in another summary is another to-do.
        assertTrue(Regex("[0-9a-f]{64}").matches(report))
        assertNotEquals(gather, LibraryDocs.todoId("builtin:memo", done))
        assertEquals("3층", s.events.single().place)
        assertEquals("15:00", s.events.single().time)
        assertTrue(d.titleAuto)
        val item = d.item()
        assertEquals(listOf(2, 1, 1), listOf(item.todoCount, item.todoDone, item.eventCount))
        assertEquals("예산을 정했다. 다음 주에 다시 본다.", item.snippet)
    }

    @Test fun todosOfACallKeepWhoseTheyAre() {
        val call = SummaryResult("통화", RecordingType.CALL, "약속", call = CallSection("하늘", "일정", myTodos = listOf("전화"), theirTodos = listOf("답장 (기한: 내일)")))
        val s = DocSamples.doc(r = call).summaries.single()
        assertEquals(listOf(DocTodo("전화", "나"), DocTodo("답장", "상대", "내일")), s.todos.map { it.copy(id = "") })
        assertEquals(listOf("상대: 하늘", "용건: 일정"), s.sections.first().items)
    }

    @Test fun marksFollowTheValuesAndNothingElse() {
        val a = DocSamples.doc()
        assertEquals(a.base, DocSamples.doc(rec = DocSamples.recording().copy(updatedAtMs = 99, starred = true)).base)
        assertEquals(DocMarks.summary("builtin:meeting", DocSamples.meeting.summary), a.base.summary)
        // The same text in another summary is another value.
        assertNotEquals(a.base.summary, DocMarks.summary("builtin:memo", DocSamples.meeting.summary))
        val none = build(DocInput(DocSamples.recording(), deviceId = DocSamples.DEVICE))
        assertFalse("summary" in Json.parseToJsonElement(none.encode()).jsonObject.getValue("base").jsonObject)
        assertNull(none.primary)
    }

    @Test fun withoutAHashTheUidComesFromTheRow() {
        val r = DocSamples.recording(7, sha = null)
        val d = build(DocInput(r, deviceId = DocSamples.DEVICE))
        assertTrue(Regex("[0-9a-f]{32}").matches(d.uid))
        assertEquals(d.uid, build(DocInput(r.copy(title = "다른 제목"), deviceId = DocSamples.DEVICE)).uid)
    }

    @Test fun aLongTranscriptLosesItsEndAndSaysSo() {
        val many = DocSamples.recording().copy(transcriptJson = DocSamples.json(Transcript("", List(2000) { TranscriptWord("말 $it", it * 10_000L, it * 10_000L + 500, "speaker_${it % 2 + 1}") }, true)))
        val one = DocSamples.recording().copy(transcriptJson = DocSamples.json(Transcript("가\u0001😀".repeat(20_000))))
        for (rec in listOf(many, one)) {
            val d = LibraryDocs.build(DocInput(rec, listOf(DocSamples.summary(DocSamples.meeting)), deviceId = DocSamples.DEVICE), DocSamples.seoul, maxBytes = 40_000)
            assertTrue(d.encode().toByteArray().size <= 40_000)
            assertTrue(d.transcript.size > 1)
            assertEquals(LibraryDocs.CUT, d.transcript.last().text)
        }
    }

    @Test fun readsTheSameFromTheDatabase() {
        BackupTestDb().use { db ->
            BackupSamples.recording(db, 3, transcript = "안녕하세요")
            BackupSamples.children(db, 3)
            db.exec("UPDATE recordings SET transcriptJson = ? WHERE id = 3", listOf(DocSamples.json(Transcript("안녕하세요"))))
            db.exec("UPDATE summaries SET resultJson = ? WHERE recordingId = 3", listOf(Json.encodeToString(SummaryResult.serializer(), DocSamples.meeting)))
            val d: LibraryDoc = build(LibraryDocs.read(db, 3, DocSamples.DEVICE)!!)
            assertEquals("제목 3", d.title)
            assertEquals(DocSamples.meeting.summary, d.primary!!.summary)
            assertEquals("안녕하세요", d.transcript.single().text)
            assertNull(LibraryDocs.read(db, 4, DocSamples.DEVICE))
        }
    }
}
