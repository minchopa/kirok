package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.CallSection
import io.github.stopthinkingman.kirok.data.model.MindNode
import io.github.stopthinkingman.kirok.data.model.MindmapBuilder
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MindmapBuilderTest {
    private val summary = SummaryResult(
        title = "김팀장과의 통화",
        type = RecordingType.CALL,
        summary = "견적서를 금요일까지 보내기로 했다. 다음 주 화요일에 미팅한다.",
        keywords = listOf("견적", "미팅"),
        call = CallSection(counterpart = "김팀장", purpose = "견적 협의", promises = listOf("금요일 견적서"), myTodos = listOf("견적서 작성", "장소 예약")),
    )

    @Test
    fun rootIsTitleBranchesAreSections() {
        val m = MindmapBuilder.fromSummary(summary)
        assertEquals("김팀장과의 통화", m.label)
        assertEquals(listOf("핵심 요약", "통화", "약속한 것", "내 할 일", "키워드"), m.children.map { it.label })
        assertEquals(listOf("견적서를 금요일까지 보내기로 했다.", "다음 주 화요일에 미팅한다."), m.children[0].children.map { it.label })
        assertEquals(listOf("견적서 작성", "장소 예약"), m.children[3].children.map { it.label })
        assertEquals(listOf("#견적", "#미팅"), m.children.last().children.map { it.label })
        assertEquals(3, m.depth)
    }

    @Test
    fun emptySectionsAreDroppedAndLongLabelsClipped() {
        val long = "가".repeat(200)
        val m = MindmapBuilder.fromSummary(SummaryResult(title = long, type = RecordingType.MEMO, summary = ""))
        assertTrue(m.children.isEmpty())
        assertEquals(MindmapBuilder.MAX_LABEL, m.label.length)
        assertTrue(m.label.endsWith("…"))
    }

    @Test
    fun aiMindmapIsPreferred() {
        val ai = MindNode("주간 회의", listOf(MindNode("일정", listOf(MindNode("출시일 1월 15일")), t = "02:10")))
        assertSame(ai, MindmapBuilder.forSummary(summary.copy(mindmap = ai)))
        assertEquals("김팀장과의 통화", MindmapBuilder.forSummary(summary).label)
    }

    @Test
    fun markdownOutline() {
        val ai = MindNode("주간 회의", listOf(MindNode("일정", listOf(MindNode("QA 2주"), MindNode("베타 1주")), t = "02:10")))
        assertEquals("- 주간 회의\n  - 일정 [02:10]\n    - QA 2주\n    - 베타 1주", MindmapBuilder.toMarkdown(ai))
    }
}
