package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryParseException
import io.github.stopthinkingman.kirok.data.model.SummaryParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryParserTest {
    @Test fun parseLabels() {
        val result = SummaryParser.parse("""{"summary":"요약","speaker_labels":[null,{"id":"화자 1","name":"나","confidence":"high"}]}""")
        assertEquals("나", result.speakerLabels.single().name)
        assertTrue(SummaryParser.parse("""{"summary":"요약","speaker_labels":"bad"}""").speakerLabels.isEmpty())
    }
    @Test
    fun callSummary() {
        val s = SummaryParser.parse(
            """{"title":"점심 약속 조율","type":"call","summary":"금요일 12시 점심 약속.\n장소는 강남역.","keywords":["점심","강남역"],
               "call":{"counterpart":"홍길동","purpose":"점심 약속","promises":["금요일 12시 강남역"],
                       "my_todos":["식당 예약"],"their_todos":[{"task":"자료 전달","due":"목요일"}]}}""",
        )
        assertEquals(RecordingType.CALL, s.type)
        assertEquals("금요일 12시 점심 약속.", s.firstLine)
        assertEquals("홍길동", s.call!!.counterpart)
        assertEquals(listOf("자료 전달 (기한: 목요일)"), s.call!!.theirTodos)
        assertEquals(2, s.todoCount)
        assertNull(s.meeting)
        assertTrue(s.toPlainText().contains("■ 내 할 일"))
    }

    @Test
    fun meetingSummaryWithObjectItems() {
        val s = SummaryParser.parse(
            """{"title":"주간 회의","type":"meeting","summary":"출시 일정 논의",
               "meeting":{"agenda":[{"topic":"출시","discussion":"2주 연기"}],"decisions":["12/20 출시"],
                          "action_items":[{"owner":"김팀장","task":"QA 일정 공유","due":"월요일"}],"open_issues":["예산"]}}""",
        )
        assertEquals(RecordingType.MEETING, s.type)
        assertEquals(listOf("출시 (2주 연기)"), s.meeting!!.agenda)
        assertEquals(listOf("QA 일정 공유 (담당: 김팀장, 기한: 월요일)"), s.meeting!!.actionItems)
        assertEquals(1, s.todoCount)
    }

    @Test
    fun lectureUnderSectionsKey() {
        val s = SummaryParser.parse(
            """{"result":{"title":"운영체제 3강","type":"lecture","summary":"스케줄링",
               "sections":{"outline":["FCFS","RR"],"key_concepts":["문맥 교환"],"examples":["타임 퀀텀"],"review_questions":["RR의 단점은?"]}}}""",
        )
        assertEquals(RecordingType.LECTURE, s.type)
        assertEquals(listOf("FCFS", "RR"), s.lecture!!.outline)
        assertEquals(listOf("RR의 단점은?"), s.lecture!!.reviewQuestions)
    }

    @Test
    fun memoFlattenedAtTopLevelInCodeFence() {
        val s = SummaryParser.parse(
            "```json\n{\"title\":\"아이디어\",\"type\":\"memo\",\"summary\":\"앱 아이디어\",\"body\":\"녹음 자동 정리\",\"ideas\":[\"QR 페어링\"],\"next_actions\":[\"스파이크\"]}\n```",
        )
        assertEquals(RecordingType.MEMO, s.type)
        assertEquals("녹음 자동 정리", s.memo!!.body)
        assertEquals(listOf("스파이크"), s.memo!!.nextActions)
    }

    @Test
    fun bridgeSchemaAutoTemplateWithNullableDetails() {
        val s = SummaryParser.parse(
            """{"title":"주간 회의","type":"meeting","summary":"출시 일정","keywords":["출시"],
               "call_details":null,"lecture_details":null,"memo_details":null,
               "meeting_details":{"agenda_items":[{"topic":"출시","points":["2주 연기","QA 부족"]}],"decisions":["12/20 출시"],
                 "action_items":[{"task":"QA 일정 공유","owner":"김팀장","due":""}],"open_issues":[]}}""",
        )
        assertEquals(RecordingType.MEETING, s.type)
        assertEquals(listOf("출시 (2주 연기; QA 부족)"), s.meeting!!.agenda)
        assertEquals(listOf("QA 일정 공유 (담당: 김팀장)"), s.meeting!!.actionItems)
        assertNull(s.call)
        assertNull(s.memo)
        assertNull(s.lecture)
    }

    @Test
    fun bridgeSchemaLectureAndCall() {
        val l = SummaryParser.parse(
            """{"title":"OS","type":"lecture","summary":"스케줄링","keywords":[],
               "lecture_details":{"outline":["FCFS"],"key_concepts":[{"term":"문맥 교환","explanation":"CPU 상태 저장"}],"examples":[],"review_questions":["RR?"]}}""",
        )
        assertEquals(listOf("문맥 교환 (CPU 상태 저장)"), l.lecture!!.keyConcepts)
        val c = SummaryParser.parse(
            """{"title":"통화","type":"call","summary":"용건","keywords":[],
               "call_details":{"counterparty":"","purpose":"배송 문의","commitments":["내일 오전 배송"],"my_todos":[],"their_todos":["송장 문자"]}}""",
        )
        assertNull(c.call!!.counterpart) // empty string → unknown
        assertEquals("배송 문의", c.call!!.purpose)
        assertEquals(listOf("내일 오전 배송"), c.call!!.promises)
        assertEquals(1, c.todoCount)
    }

    @Test
    fun unknownTypeFallsBack() {
        val s = SummaryParser.parse("""{"title":"t","type":"weird","summary":"요약"}""", RecordingType.CALL)
        assertEquals(RecordingType.CALL, s.type)
    }

    @Test
    fun missingTitleDerivedFromSummary() {
        val s = SummaryParser.parse("""{"type":"memo","summary":"첫 줄 요약\n둘째 줄"}""")
        assertEquals("첫 줄 요약", s.title)
    }

    @Test(expected = SummaryParseException::class)
    fun invalidJson() {
        SummaryParser.parse("not json")
    }

    @Test(expected = SummaryParseException::class)
    fun emptySummary() {
        SummaryParser.parse("""{"title":"x"}""")
    }

    // ---- v2: interview / brief templates and the optional mind map

    @Test
    fun interviewAndBriefSections() {
        val i = SummaryParser.parse(
            """{"title":"채용 인터뷰","type":"interview","summary":"개발자 인터뷰","keywords":[],
               "interview_details":{"interviewee":"홍길동","qa":[{"question":"지원 동기?","answer":"성장"},"자기소개"],
               "key_quotes":["배우는 게 좋다"],"insights":["협업 중시"],"follow_ups":["포트폴리오 요청"]}}""",
        )
        assertEquals(RecordingType.INTERVIEW, i.type)
        assertEquals("홍길동", i.interview!!.interviewee)
        assertEquals("지원 동기?", i.interview!!.qa[0].question)
        assertEquals("성장", i.interview!!.qa[0].answer)
        assertEquals("자기소개", i.interview!!.qa[1].question)
        assertEquals(1, i.todoCount)
        assertTrue(i.toPlainText().contains("■ 인상적인 발언"))

        val b = SummaryParser.parse(
            """{"title":"요점","type":"brief","summary":"짧게","brief_details":{"one_liner":"출시 연기","key_points":["QA 부족","1월 15일"],"action_items":["공지","일정 갱신"]}}""",
        )
        assertEquals(RecordingType.BRIEF, b.type)
        assertEquals("출시 연기", b.brief!!.oneLiner)
        assertEquals(listOf("QA 부족", "1월 15일"), b.brief!!.keyPoints)
        assertEquals(2, b.todoCount)
        assertEquals(listOf("핵심", "할 일"), b.sections().map { it.title })
    }

    @Test
    fun mindmapParsedLeniently() {
        val r = SummaryParser.parse(
            """{"title":"주간 회의","type":"meeting","summary":"요약","meeting_details":{"decisions":["출시"]},
               "mindmap":{"label":"주간 회의","children":[
                 {"label":"일정","t":"02:10","children":[{"label":"출시일 1월 15일 확정","children":["QA 2주","베타 1주"]}]},
                 {"label":"예산","t":"99:99"},
                 {"label":"","children":["버려짐"]},
                 "리스크"]}}""",
            durationMs = 30 * 60_000L,
        )
        val m = r.mindmap!!
        assertEquals("주간 회의", m.label)
        assertEquals(listOf("일정", "예산", "리스크"), m.children.map { it.label })
        assertEquals("02:10", m.children[0].t)
        assertNull(m.children[1].t) // invalid timestamp dropped, node kept
        assertEquals(listOf("QA 2주", "베타 1주"), m.children[0].children[0].children.map { it.label })
        assertEquals(listOf("출시"), r.meeting!!.decisions)
    }

    @Test
    fun mindmapTimestampMustBeWithinRecording() {
        val r = SummaryParser.parse(
            """{"title":"t","type":"memo","summary":"s","mindmap":{"label":"r","children":[{"label":"a","t":"12:00"},{"label":"b","t":"1:02:03"}]}}""",
            durationMs = 10 * 60_000L,
        )
        assertNull(r.mindmap!!.children[0].t)
        assertNull(r.mindmap!!.children[1].t)
        val ok = SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":{"label":"r","children":[{"label":"b","t":"1:02:03"}]}}""", durationMs = 2 * 3_600_000L)
        assertEquals("1:02:03", ok.mindmap!!.children[0].t)
    }

    @Test
    fun mindmapCapsDepthAndNodeCountAndSurvivesGarbage() {
        fun nest(d: Int): String = if (d == 0) "\"leaf\"" else """{"label":"n$d","children":[${nest(d - 1)}]}"""
        val deep = SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":${nest(9)}}""").mindmap!!
        assertEquals(SummaryParser.MINDMAP_MAX_DEPTH, deep.depth)
        val many = (1..500).joinToString(",") { "\"x$it\"" }
        val wide = SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":{"label":"r","children":[$many]}}""").mindmap!!
        assertEquals(SummaryParser.MINDMAP_MAX_NODES, wide.size)
        // broken mind map: summary still parses, mind map omitted
        val broken = SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":[1,2]}""")
        assertNull(broken.mindmap)
        assertNull(SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":null}""").mindmap)
        assertNull(SummaryParser.parse("""{"title":"t","type":"memo","summary":"s","mindmap":{"label":""}}""").mindmap)
    }

    @Test
    fun storedV1SummaryJsonStillDecodes() {
        // summaryJson written by v0.1 (no interview/brief/mindmap keys) must keep loading
        val v1 = """{"title":"t","type":"CALL","summary":"s","keywords":[],"call":{"counterpart":"a","promises":[],"myTodos":["x"],"theirTodos":[]}}"""
        val r = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(io.github.stopthinkingman.kirok.data.model.SummaryResult.serializer(), v1)
        assertNull(r.mindmap)
        assertNull(r.interview)
        assertEquals(1, r.todoCount)
    }

    @Test
    fun autoNeverMeansExplicitOnlyTemplates() {
        assertEquals(RecordingType.INTERVIEW, RecordingType.fromWire("interview"))
        assertEquals(RecordingType.BRIEF, RecordingType.fromWire("BRIEF"))
        assertTrue(RecordingType.INTERVIEW.requiresNewBridge)
        assertTrue(RecordingType.AUTO !in RecordingType.CONTENT_TYPES)
        assertEquals(listOf("auto", "call", "meeting", "lecture", "memo"), RecordingType.LEGACY_TEMPLATES.map { it.wire })
    }

    @Test
    fun theTitleComesFromTheFirstLineThatSaysSomething() {
        fun title(json: String) = SummaryParser.parse(json).title
        assertEquals("회의 내용", title("""{"title":"","type":"memo","summary":"\n  \n 회의 내용\n둘째 줄"}"""))
        assertEquals("첫 줄", title("""{"title":"  ","type":"memo","summary":"첫 줄\n둘째 줄"}"""))
        assertEquals("제목 없음", title("""{"title":"","type":"meeting","summary":" \n","meeting":{"decisions":["가"]}}"""))
    }
}
