package io.github.stopthinkingman.kirok.ui.common

import io.github.stopthinkingman.kirok.network.stt.MaiErrors

/**
 * A stored state reason as it is shown: what it means for the user first, the server's own words apart. Rows written by
 * earlier versions keep their text and are only read differently; one that is not recognized is shown as it is.
 */
object ReasonText {
    data class Parts(val guide: String, val server: String? = null)

    private const val CODE = "\\((\\d{3}): (.*)\\)"
    /** "MAI 서버 오류 (503: said). guide", with the server's words in the middle. */
    private val OLD = Regex(
        "(MAI 서버 오류|MAI 전사 요청 실패|MAI API 키와 권한을 확인해 주세요\\.|OpenRouter 크레딧을 충전해 주세요\\.|오디오 파일이 너무 큽니다\\.) $CODE(?:\\. ?(.*))?",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val OLD_RESULT = Regex("(${Regex.escape(MaiErrors.BAD_RESPONSE)}) \\((.*)\\) (${Regex.escape(MaiErrors.BILLED)})", RegexOption.DOT_MATCHES_ALL)

    /** Read as "is charging and waits" in earlier versions. */
    private val CHARGE = mapOf(
        "충전 중 대기 중" to "충전기를 연결하면 전사합니다",
        "충전 중 화자 분리 대기 (인식은 끝났습니다)" to "충전기를 연결하면 화자를 나눕니다. 글자 인식은 끝났습니다",
    )

    fun of(stored: String): Parts {
        CHARGE[stored]?.let { return Parts(it) }
        val at = stored.indexOf(MaiErrors.SERVER)
        if (at > 0) return Parts(stored.take(at), stored.drop(at + MaiErrors.SERVER.length).ifBlank { null })
        OLD.matchEntire(stored)?.destructured?.let { (what, code, said, rest) ->
            return Parts("$what ($code)" + if (rest.isBlank()) "" else ". $rest", said)
        }
        OLD_RESULT.matchEntire(stored)?.destructured?.let { (what, said, billed) -> return Parts("$what $billed", said) }
        return Parts(stored)
    }
}
