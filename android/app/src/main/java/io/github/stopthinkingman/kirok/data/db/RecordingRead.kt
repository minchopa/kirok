package io.github.stopthinkingman.kirok.data.db

import io.github.stopthinkingman.kirok.data.model.RecordingState
import kotlinx.coroutines.CancellationException

/*
 * A row of `recordings` can be larger than the 2 MB of an Android CursorWindow (the word timings of a recording of a few
 * hours), and then reading it fails. So lists never select the bodies, and one row is read again in parts when it does
 * not fit.
 */

/** What the queues, sweeps and deletions look at: a [RecordingEntity] or a [RecordingHead]. */
interface QueueRow {
    val id: Long
    val state: RecordingState
    val stateReason: String?
    val attempts: Int
    val updatedAtMs: Long
    val interactionId: String?
    val remoteFileName: String?
    val deletedAtMs: Long?
    val hasTranscript: Boolean
}

/**
 * One recording of a list, without its bodies. A separate type, not a half-filled [RecordingEntity], so it can never be
 * written back: read the whole row by [id] for that.
 */
data class RecordingHead(
    override val id: Long,
    val mediaUri: String,
    val displayName: String,
    val relativePath: String?,
    val volume: String?,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSec: Long,
    val title: String?,
    val tags: String?,
    override val state: RecordingState,
    override val stateReason: String?,
    override val attempts: Int,
    override val updatedAtMs: Long,
    override val interactionId: String?,
    override val remoteFileName: String?,
    override val deletedAtMs: Long?,
    override val hasTranscript: Boolean,
) : QueueRow

/** The queries on `recordings` that matter for the row size (also run against real SQLite by the tests). */
object RecordingSql {
    /** Exactly the fields of [RecordingHead]. */
    const val HEAD = "id, mediaUri, displayName, relativePath, volume, sizeBytes, durationMs, dateAddedSec, title, tags, state, " +
        "stateReason, attempts, updatedAtMs, interactionId, remoteFileName, deletedAtMs, (transcriptText IS NOT NULL) AS hasTranscript"

    const val IN_STATES = "SELECT $HEAD FROM recordings WHERE state IN (:states) AND deletedAtMs IS NULL ORDER BY id"
    const val ALL_ROWS = "SELECT $HEAD FROM recordings ORDER BY id"
    const val TOMBSTONES = "SELECT $HEAD FROM recordings WHERE deletedAtMs IS NOT NULL ORDER BY id"
    const val WITH_TAGS = "SELECT $HEAD FROM recordings WHERE tags IS NOT NULL AND deletedAtMs IS NULL"
    const val WITH_REMOTE_FILE = "SELECT $HEAD FROM recordings WHERE remoteFileName IS NOT NULL ORDER BY id"
    const val PENDING_TRANSCRIPTIONS =
        "SELECT $HEAD FROM recordings WHERE state IN ('QUEUED','RETRYING','UPLOADING') AND interactionId IS NULL AND transcriptText IS NULL"
    const val WITH_REASON = "SELECT $HEAD FROM recordings WHERE deletedAtMs IS NULL AND state = 'DETECTED' AND stateReason = :reason ORDER BY id"

    /** The text columns that are read in parts when the whole row does not fit. */
    val LARGE = listOf("transcriptJson", "transcriptText", "summaryJson", "summaryText", "searchExtra", "userNote")

    const val WHOLE = "SELECT * FROM recordings WHERE id = :id"

    /** Every column of the row, the [LARGE] ones as null. */
    const val WITHOUT_LARGE = "SELECT id, mediaUri, displayName, relativePath, mimeType, source, sizeBytes, durationMs, dateAddedSec, " +
        "audioSha256, counterpart, recordedAtMs, state, stateReason, autoEligible, title, type, summaryTemplate, summaryProvider, " +
        "includeMindmap, NULL AS summaryJson, NULL AS summaryText, summaryFirstLine, todoCount, bridgeJobId, NULL AS transcriptText, " +
        "NULL AS transcriptJson, diarized, interactionId, remoteFileName, attempts, costMicros, createdAtMs, updatedAtMs, deletedAtMs, " +
        "starred, starredAtMs, NULL AS userNote, titleEdited, tags, sourceId, contentTimeMs, volume, transcriptRev, collectionId, " +
        "askExcluded, NULL AS searchExtra FROM recordings WHERE id = :id"
}

/** A text column read with `substr()`. */
object LargeText {
    /** Characters; at most four bytes each, so one part is well inside a CursorWindow. */
    const val SLICE = 256_000

    /** [slice]: `substr(column, from, length)`. Null: the column is null. */
    inline fun join(length: Int = SLICE, slice: (from: Long, length: Int) -> String?): String? {
        var from = 1L
        val all = StringBuilder()
        while (true) {
            val part = slice(from, length) ?: return if (from == 1L) null else all.toString()
            all.append(part)
            // substr counts code points, String.length UTF-16 units: a full part is never shorter than asked.
            if (part.length < length) return all.toString()
            from += length
        }
    }
}

/** [whole] first; a row that cannot be read at once is read [inParts]. */
internal suspend fun <T> wholeOrInParts(whole: suspend () -> T, inParts: suspend () -> T): T = try {
    whole()
} catch (e: CancellationException) {
    throw e
} catch (_: RuntimeException) {
    // SQLiteBlobTooBigException, or IllegalStateException on some versions. Anything else fails in the parts too.
    inParts()
}
