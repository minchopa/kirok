package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.network.stt.MaiErrors
import io.github.stopthinkingman.kirok.ui.common.ReasonText
import io.github.stopthinkingman.kirok.ui.common.ReasonText.Parts
import org.junit.Assert.assertEquals
import org.junit.Test

/** The user's part of a stored reason comes first, for new rows and for the ones that are there. */
class ReasonTextTest {
    private val billed = "요금이 청구됐을 수 있으니 확인 후 다시 시도해 주세요."
    private val hint = "기기 내 화자 분리 모델을 받은 뒤 다시 시도하면 해결될 수 있습니다."

    @Test fun new() {
        val body = """{"error":{"message":"Internal (temporary) failure. Retry"}}"""
        assertEquals(Parts("MAI 서버 오류 (503). $billed $hint", "Internal (temporary) failure. Retry"), ReasonText.of(MaiErrors.message(503, body, "tok-123", hint)))
        assertEquals(Parts("MAI 서버 오류 (502). $billed"), ReasonText.of(MaiErrors.message(502, null, "tok-123", null)))
        assertEquals(Parts("${MaiErrors.BAD_RESPONSE} $billed", "no audio"), ReasonText.of(MaiErrors.badResponse("""{"error":{"message":"no audio"}}""", "tok-123")))
        assertEquals("a line break of the server is no border", Parts("MAI API 키와 권한을 확인해 주세요 (401).", "a 서버 응답: b"),
            ReasonText.of(MaiErrors.message(401, """{"error":{"message":"a\n서버 응답: b"}}""", "tok-123", null)))
    }

    /** As version 0.11.0 wrote them before this change. */
    @Test fun old() {
        for ((stored, want) in listOf(
            "MAI 서버 오류 (503: Internal (temporary) failure. Retry). $billed $hint" to Parts("MAI 서버 오류 (503). $billed $hint", "Internal (temporary) failure. Retry"),
            "MAI 서버 오류 (504: timeout). $billed" to Parts("MAI 서버 오류 (504). $billed", "timeout"),
            "MAI 전사 요청 실패 (408: slow). $hint" to Parts("MAI 전사 요청 실패 (408). $hint", "slow"),
            "MAI 전사 요청 실패 (400: Unknown field enhancedMode.modelOptions.timestamps)" to Parts("MAI 전사 요청 실패 (400)", "Unknown field enhancedMode.modelOptions.timestamps"),
            "MAI API 키와 권한을 확인해 주세요. (401: Access denied)" to Parts("MAI API 키와 권한을 확인해 주세요. (401)", "Access denied"),
            "${MaiErrors.BAD_RESPONSE} (no audio) $billed" to Parts("${MaiErrors.BAD_RESPONSE} $billed", "no audio"),
        )) assertEquals(want, ReasonText.of(stored))
    }

    @Test fun `waiting for the charger does not sound like charging`() {
        assertEquals(Parts("충전기를 연결하면 전사합니다"), ReasonText.of("충전 중 대기 중"))
        assertEquals("충전기를 연결하면 화자를 나눕니다. 글자 인식은 끝났습니다", ReasonText.of("충전 중 화자 분리 대기 (인식은 끝났습니다)").guide)
    }

    @Test fun `anything else is shown as it is`() {
        for (s in listOf("", "MAI 전사 요청 실패 (400)", "MAI 서버 오류 (502). $billed", WifiWait.REASON, "화자 분리 후 요약합니다", "Gemini 서버 오류(503). 잠시 후 자동으로 다시 시도합니다.", "\n서버 응답: x"))
            assertEquals(Parts(s), ReasonText.of(s))
    }
}
