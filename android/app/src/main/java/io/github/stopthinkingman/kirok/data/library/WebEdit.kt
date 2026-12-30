package io.github.stopthinkingman.kirok.data.library

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What was changed on the web and waits at the bridge (WEB_LIBRARY_PLAN §3). */
@Serializable
data class WebEdit(
    val id: String,
    val uid: String,
    val rev: Long,
    @SerialName("set") val values: Values = Values(),
    val base: Map<String, String> = emptyMap(),
    val action: String = "",
) {
    @Serializable
    data class Values(
        val title: String? = null, val note: String? = null, val tags: List<String>? = null, val summary: String? = null,
        /** Checks of to-dos by [DocTodo.id]. Each is a field of its own, `todo:<id>`. */
        val todos: Map<String, Boolean>? = null,
    ) {
        val fields: Set<String> get() = setOfNotNull(TITLE.takeIf { title != null }, NOTE.takeIf { note != null }, TAGS.takeIf { tags != null }, SUMMARY.takeIf { summary != null }) +
            todos.orEmpty().keys.map { TODO + it }
    }

    companion object {
        const val TITLE = "title"
        const val NOTE = "note"
        const val TAGS = "tags"
        const val SUMMARY = "summary"
        const val TODO = "todo:"
        const val TRASH = "trash"
        const val RESTORE = "restore"
        const val PURGE = "purge"
    }
}

@Serializable
data class EditAnswer(val outcome: String, val fields: Map<String, String> = emptyMap(), val reason: String = "", val rev: Long) {
    companion object {
        const val APPLIED = "applied"
        const val CONFLICT = "conflict"
        const val REJECTED = "rejected"
    }
}
