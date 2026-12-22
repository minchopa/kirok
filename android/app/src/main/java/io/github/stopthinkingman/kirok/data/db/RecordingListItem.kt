package io.github.stopthinkingman.kirok.data.db

import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType

/**
 * One row of the home and search lists: what a card, its filters and its sort need, never the transcript or summary
 * bodies (they made every list update read the text of all recordings). A separate type, not a half-filled
 * [RecordingEntity], so it can never be written back or exported; read the full row by [id] for that.
 */
data class RecordingListItem(
    val id: Long,
    val mediaUri: String,
    val displayName: String,
    val source: RecordingSource,
    val durationMs: Long,
    val dateAddedSec: Long,
    val recordedAtMs: Long?,
    val type: RecordingType?,
    val state: RecordingState,
    val stateReason: String?,
    val autoEligible: Boolean,
    val title: String?,
    val counterpart: String?,
    val summaryFirstLine: String?,
    val todoCount: Int,
    val starred: Boolean,
    val starredAtMs: Long?,
    val tags: String?,
    val collectionId: Long?,
    val hasNote: Boolean,
)

val RecordingListItem.tagList: List<String> get() = Tags.parse(tags)

val RecordingListItem.awaitsManualProcessing: Boolean get() = awaitsManualProcessing(state, autoEligible)

/** The list queries (also run against real SQLite by the tests). */
object ListSql {
    /** Exactly the fields of [RecordingListItem]. */
    const val COLUMNS = "id, mediaUri, displayName, source, durationMs, dateAddedSec, recordedAtMs, type, state, stateReason, " +
        "autoEligible, title, counterpart, summaryFirstLine, todoCount, starred, starredAtMs, tags, collectionId, " +
        "(userNote IS NOT NULL AND TRIM(userNote) <> '') AS hasNote"

    const val ALL = "SELECT $COLUMNS FROM recordings WHERE deletedAtMs IS NULL ORDER BY dateAddedSec DESC, id DESC"

    /** Home "Wi‑Fi 대기 중 N개": uploads that would be held now + recordings whose summary would be held now. */
    const val WIFI_WAIT_COUNT = "SELECT COUNT(*) FROM recordings WHERE deletedAtMs IS NULL AND (" +
        "(state IN ('QUEUED','RETRYING') AND transcriptText IS NULL AND interactionId IS NULL) OR " +
        "(state IN ('TRANSCRIBED','SUMMARY_PENDING') AND transcriptText IS NOT NULL))"
}
