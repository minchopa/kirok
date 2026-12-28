package io.github.stopthinkingman.kirok.network.stt

/**
 * The one rule about sending sound again without asking, whichever engine it goes to: the same stretch of a recording leaves
 * the app at most [MAX] times before the user is asked. It does not matter whether it went alone or as a part of the whole.
 * What was refused does not count: it cost nothing. With "실패하면 한 번 더 보내기" off it leaves once ([most]).
 *
 * The count is kept in the [SendStore], on the disk before each request, so no restart makes it smaller.
 */
internal object AutoSend {
    const val MAX = 2
    /** After a 5xx. */
    const val SOON_MS = 5_000L
    /** After a 408 or no answer at all: the server may still be at it. */
    const val LATER_MS = 5 * 60_000L

    /** The state reason of a recording that waits for [LATER_MS]; the queue knows it by this. */
    const val LATER_REASON = "응답을 받지 못해 5분 뒤 자동으로 한 번 더 보냅니다"

    enum class After { SOON, LATER, NEVER }

    /** What may follow a request that may have been paid for. [code] null: no answer came. An answer that cannot be read is one. */
    fun after(code: Int?): After = when (code) {
        null, 408 -> After.LATER
        in 500..599 -> After.SOON
        else -> After.NEVER
    }

    /** Turned down (it cost nothing), and not only for now: only the user sends it again. [code] null: it never got there. */
    fun refused(code: Int?): Boolean = code != null && code != 429

    /** [again]: the switch in the settings. */
    fun most(again: Boolean): Int = if (again) MAX else 1

    fun may(sent: Int, code: Int?, most: Int = MAX): Boolean = after(code) != After.NEVER && sent < minOf(most, MAX)
}
