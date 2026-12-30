package io.github.stopthinkingman.kirok.data.library

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One recording as the web library and the readable HTML show it (WEB_LIBRARY_PLAN §2). The viewer knows no types. */
@Serializable
data class LibraryDoc(
    val v: Int = 1,
    val uid: String,
    val title: String,
    @SerialName("title_auto") val titleAuto: Boolean,
    @SerialName("recorded_at") val recordedAt: String,
    @SerialName("duration_ms") val durationMs: Long,
    val type: String = "",
    @SerialName("type_label") val typeLabel: String = "",
    val folder: String = "",
    val counterpart: String = "",
    val starred: Boolean = false,
    val tags: List<String> = emptyList(),
    val note: String = "",
    val trashed: Boolean = false,
    val summaries: List<DocSummary> = emptyList(),
    val speakers: List<DocSpeaker> = emptyList(),
    val transcript: List<DocLine> = emptyList(),
    val base: DocBase = DocBase(),
) {
    val primary: DocSummary? get() = summaries.firstOrNull { it.primary } ?: summaries.firstOrNull()

    fun item(): DocItem = DocItem(
        v, uid, title, titleAuto, recordedAt, durationMs, type, typeLabel, folder, counterpart, starred, tags, trashed, speakers,
        snippet = primary?.summary.orEmpty().replace(Regex("\\s+"), " ").trim().codePoints(SNIPPET),
        todoCount = primary?.todos?.size ?: 0, todoDone = primary?.todos?.count { it.done } ?: 0, eventCount = primary?.events?.size ?: 0,
    )

    fun encode(): String = LibraryJson.encodeToString(serializer(), this)

    companion object { const val SNIPPET = 160 }
}

internal fun String.codePoints(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max))

/** Every field is written, always in the same order: the text of a document is what its hash is made from. */
internal val LibraryJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

@Serializable
data class DocSummary(
    val key: String,
    val name: String,
    val primary: Boolean,
    val summary: String,
    @SerialName("one_liner") val oneLiner: String = "",
    val sections: List<DocSection> = emptyList(),
    val todos: List<DocTodo> = emptyList(),
    val events: List<DocEvent> = emptyList(),
    val mindmap: DocNode? = null,
)

@Serializable data class DocSection(val heading: String, val items: List<String>)
/** [id]: what the web names a check by ([LibraryDocs.todoId]). */
@Serializable data class DocTodo(val text: String, val owner: String = "", val due: String = "", val done: Boolean = false, val id: String = "")
@Serializable data class DocNode(val label: String, val children: List<DocNode> = emptyList())
@Serializable data class DocSpeaker(val name: String, val ms: Long, val chars: Int)
@Serializable data class DocLine(val t: Long, val speaker: String, val text: String)

@Serializable
data class DocEvent(
    val title: String,
    val date: String = "",
    @SerialName("end_date") val endDate: String = "",
    val time: String = "",
    @SerialName("end_time") val endTime: String = "",
    val place: String = "",
    val said: String = "",
)

/** Marks of the values an edit was made from; only the app reads them. */
@Serializable
data class DocBase(val title: String = "", val note: String = "", val tags: String = "", val summary: String? = null)

/** What a list shows of a document. */
@Serializable
data class DocItem(
    val v: Int = 1,
    val uid: String,
    val title: String,
    @SerialName("title_auto") val titleAuto: Boolean,
    @SerialName("recorded_at") val recordedAt: String,
    @SerialName("duration_ms") val durationMs: Long,
    val type: String = "",
    @SerialName("type_label") val typeLabel: String = "",
    val folder: String = "",
    val counterpart: String = "",
    val starred: Boolean = false,
    val tags: List<String> = emptyList(),
    val trashed: Boolean = false,
    val speakers: List<DocSpeaker> = emptyList(),
    val snippet: String = "",
    @SerialName("todo_count") val todoCount: Int = 0,
    @SerialName("todo_done") val todoDone: Int = 0,
    @SerialName("event_count") val eventCount: Int = 0,
    /** Only in the list of the readable files. */
    val file: String? = null,
    val md: String? = null,
)
