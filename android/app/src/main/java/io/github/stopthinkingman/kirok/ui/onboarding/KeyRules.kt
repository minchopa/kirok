package io.github.stopthinkingman.kirok.ui.onboarding

/** Gemini API key helpers for the onboarding mini tutorial (RELEASE_PLAN §2.2 ①). Warnings only — never blocks. */
object KeyRules {
    const val AI_STUDIO_URL = "https://aistudio.google.com/apikey"

    private val allowed = Regex("^[A-Za-z0-9_\\-]+$")

    /** Trims what a copy from a web page typically drags along (spaces, line breaks, quotes). */
    fun clean(raw: String): String = raw.trim().trim('"', '\'', '`').trim()

    /**
     * True when [key] does not look like a Google API key: inner whitespace, unexpected characters, or a length far
     * from the usual 39 characters. Kept loose on purpose so a future key format is never rejected.
     */
    fun looksUnusual(key: String): Boolean {
        if (key.isEmpty()) return false
        if (key != key.trim() || key.any { it.isWhitespace() }) return true
        if (!allowed.matches(key)) return true
        return key.length !in 30..80
    }
}
