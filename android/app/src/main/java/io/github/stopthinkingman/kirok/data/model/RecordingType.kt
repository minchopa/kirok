package io.github.stopthinkingman.kirok.data.model

/** Where the audio came from. */
/** Where the audio came from. Stored by name: only append. */
enum class RecordingSource { VOICE, CALL, IMPORTED, RECORDED }

/**
 * Summary template / content type. Stored in Room by enum *name*, so new values are only ever appended.
 * [INTERVIEW] and [BRIEF] are explicit-only templates: `auto` never resolves to them (see V2_UX_PLAN §6.4).
 */
enum class RecordingType(val wire: String, val labelKo: String) {
    AUTO("auto", "자동"),
    CALL("call", "통화"),
    MEETING("meeting", "회의"),
    LECTURE("lecture", "강의"),
    MEMO("memo", "메모"),
    INTERVIEW("interview", "인터뷰"),
    BRIEF("brief", "핵심요약"),
    /** A user template (which one is in `summaries.templateKey`). Appended last: stored by name. */
    CUSTOM("custom", "내 템플릿");

    /** Needs a bridge that advertises it in `capabilities.templates`. */
    val requiresNewBridge: Boolean get() = this == INTERVIEW || this == BRIEF || this == CUSTOM

    companion object {
        fun fromWire(value: String?): RecordingType? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }

        /** Built-in templates offered in pickers (no CUSTOM: user templates are listed separately). */
        val BUILTIN = listOf(AUTO, CALL, MEETING, LECTURE, MEMO, INTERVIEW, BRIEF)

        /** Templates every bridge (v0.1+) understands. */
        val LEGACY_TEMPLATES = listOf(AUTO, CALL, MEETING, LECTURE, MEMO)

        /** Concrete content types shown as filters (no AUTO). */
        val CONTENT_TYPES = listOf(CALL, MEETING, LECTURE, MEMO, INTERVIEW, BRIEF)
    }
}
