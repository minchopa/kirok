package io.github.stopthinkingman.kirok.ui.detail.ask

import io.github.stopthinkingman.kirok.data.db.AskMessageEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.model.Timestamps
import io.github.stopthinkingman.kirok.data.model.Utterance
import io.github.stopthinkingman.kirok.network.bridge.AskCitation
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.AskTurn

/** A citation after on-device validation: [ms] is null when the time could not be trusted (shown, not seekable). */
data class CheckedCitation(val label: String, val quote: String, val ms: Long?)

object AskLogic {
    /** Static suggestion chips per type (shown offline and with old bridges too). */
    fun suggestions(type: RecordingType?): List<String> = when (type) {
        RecordingType.CALL -> listOf("약속한 내용만 정리해줘", "내가 해야 할 일은?", "금액이나 날짜가 언급됐어?")
        RecordingType.MEETING -> listOf("결정된 사항은?", "담당자별 할 일 정리", "아직 결론 안 난 것은?")
        RecordingType.LECTURE -> listOf("핵심 개념 3가지", "시험에 나올 만한 내용", "쉬운 말로 다시 설명")
        RecordingType.MEMO -> listOf("다음에 할 일 뽑아줘", "한 문단으로 정리")
        RecordingType.INTERVIEW -> listOf("인상적인 발언은?", "질문별 답변 요약")
        RecordingType.BRIEF, RecordingType.CUSTOM, RecordingType.AUTO, null -> listOf("핵심만 세 줄로", "내가 해야 할 일은?", "언급된 날짜·숫자 정리")
    }

    /** The bridge is stateless: the app sends the last [AskRequest.MAX_HISTORY_PAIRS] Q/A pairs, each capped. */
    fun history(messages: List<AskMessageEntity>): List<AskTurn> =
        messages.takeLast(AskRequest.MAX_HISTORY_PAIRS * 2)
            .map { AskTurn(it.role, it.text.take(AskRequest.MAX_HISTORY_TEXT)) }

    private fun norm(s: String) = s.filter { !it.isWhitespace() && it !in "\"'“”‘’.,!?…" }

    /**
     * Re-checks a bridge citation: the time must parse, lie within the recording and — when word timings exist —
     * the quote should appear in an utterance within ±30 s. Otherwise it stays a plain quote (no wrong jumps).
     */
    fun check(c: AskCitation, utterances: List<Utterance>, durationMs: Long): CheckedCitation {
        val ms = Timestamps.validWithin(c.t, durationMs)
        val verified = ms != null && (utterances.isEmpty() || c.quote.isBlank() || run {
            val q = norm(c.quote).take(12)
            q.isEmpty() || utterances.any { u -> u.startMs in (ms - 30_000)..(ms + 30_000) && q in norm(u.text) }
        })
        return CheckedCitation(c.t.takeIf { verified }.orEmpty(), c.quote, if (verified) ms else null)
    }
}
