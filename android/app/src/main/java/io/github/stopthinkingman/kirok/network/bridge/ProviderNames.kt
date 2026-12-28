package io.github.stopthinkingman.kirok.network.bridge

/** What people read for a CLI the bridge names. The names on the wire (`claude`, `codex`, `agy`) never change. */
object ProviderNames {
    const val CLAUDE = "Claude"
    const val CODEX = "Codex"
    const val AGY = "Antigravity(Gemini)"

    /** A name this app does not know is shown as sent, with a capital first letter. */
    fun label(wire: String): String = when (wire.trim().lowercase()) {
        "claude" -> CLAUDE
        "codex" -> CODEX
        "agy" -> AGY
        else -> wire.trim().replaceFirstChar { it.uppercaseChar() }
    }
}
