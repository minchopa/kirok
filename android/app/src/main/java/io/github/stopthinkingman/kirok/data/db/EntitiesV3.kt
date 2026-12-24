package io.github.stopthinkingman.kirok.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

/*
 * v3 tables (V3_PLAUD_PLAN.md §7.2). Phase 2 tables are created now too so the DB version moves only once.
 * Every table with a `recordingId` column must be listed in [TombstoneTables] (checked by a unit test).
 */

/** A registered folder (§3.2). `kind` = [KIND_MEDIASTORE] | [KIND_SAF], `mode` = [MODE_WATCH] | [MODE_EXCLUDE]. */
@Serializable
@Entity(tableName = "watch_sources", indices = [Index(value = ["treeUri"]), Index(value = ["relativePath"])])
data class WatchSourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val mode: String = MODE_WATCH,
    /** MediaStore volume name (`external_primary` for internal storage). */
    val volume: String? = null,
    /** Normalized `RELATIVE_PATH` ("Recordings/Call/"). */
    val relativePath: String? = null,
    /** Tree URI with a persisted read grant. */
    val treeUri: String? = null,
    val displayName: String,
    val recursive: Boolean = true,
    /** false = paused (registration kept, no new detection). */
    val enabled: Boolean = true,
    /** Files older than this instant are never ingested (§4). */
    val cutoffMs: Long,
    val cutoffPreset: String = PRESET_NOW,
    /** Set when a past cut-off was approved after seeing count/cost (I4). */
    val cutoffConfirmedAtMs: Long? = null,
    val autoProcess: Boolean = true,
    /** `builtin:<wire>` | `custom:<id>`; null = global default. */
    val defaultTemplateKey: String? = null,
    val extraTemplateKeys: String? = null,
    val defaultCollectionId: Long? = null,
    /** URIs approved in the past-cut-off confirmation sheet: the only exception to the bulk cap (I5). */
    val approvedUrisJson: String? = null,
    /** Approved back-fill is listed only (not auto-processed): "목록에만 넣기". */
    val approvedListOnly: Boolean = false,
    val removedAtMs: Long? = null,
    val lastScanMs: Long? = null,
    val lastError: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val isSaf: Boolean get() = kind == KIND_SAF
    val isExclude: Boolean get() = mode == MODE_EXCLUDE

    companion object {
        const val KIND_MEDIASTORE = "MEDIASTORE"
        const val KIND_SAF = "SAF"
        const val MODE_WATCH = "WATCH"
        const val MODE_EXCLUDE = "EXCLUDE"
        const val PRESET_INSTALL = "INSTALL"
        const val PRESET_NOW = "NOW"
        const val PRESET_D7 = "D7"
        const val PRESET_D30 = "D30"
        const val PRESET_CUSTOM = "CUSTOM"
        const val VOLUME_PRIMARY = "external_primary"
    }
}

/** Per-URI verdict of an evaluated candidate so the next scan does not hash it again (§3.3). */
@Entity(tableName = "scan_ledger", indices = [Index(value = ["seenAtMs"])])
data class ScanLedgerEntity(
    @PrimaryKey val uri: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val sha256: String? = null,
    /** Existing recording this URI duplicates (tombstones included). Kept on purge: prevents re-ingest. */
    val recordingId: Long? = null,
    /** [VERDICT_DUPLICATE] | [VERDICT_UNREADABLE] | [VERDICT_TOO_SHORT]. */
    val verdict: String,
    val seenAtMs: Long,
) {
    companion object {
        const val VERDICT_DUPLICATE = "DUPLICATE"
        const val VERDICT_UNREADABLE = "UNREADABLE"
        const val VERDICT_TOO_SHORT = "TOO_SHORT_SKIPPED"
        const val KEEP_MS = 90L * 24 * 3600 * 1000
    }
}

/** One summary per (recording, template) (§6.1). */
@Entity(
    tableName = "summaries",
    indices = [Index(value = ["recordingId", "templateKey"], unique = true), Index(value = ["state"])],
    foreignKeys = [ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)],
)
data class SummaryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    /** `builtin:<wire>` | `custom:<templateId>`. */
    val templateKey: String,
    /** Name at creation time (the chip survives deleting a user template). */
    val templateName: String,
    /** Hash of the user template content ("" for built-ins). */
    val templateHash: String,
    /** Result type wire value (`meeting`, `custom`, …). */
    val type: String,
    /** Provider that produced the result. */
    val provider: String? = null,
    /** Provider the user asked for (null = automatic order). */
    val requestedProvider: String? = null,
    val includeMindmap: Boolean? = null,
    /** [STATE_PENDING] | [STATE_RUNNING] | [STATE_DONE] | [STATE_FAILED]. */
    val state: String,
    val stateReason: String? = null,
    val bridgeJobId: String? = null,
    val idempotencyKey: String? = null,
    val attempts: Int = 0,
    /** Last successful result: kept while a re-generation runs or after it fails. */
    val resultJson: String? = null,
    val plainText: String? = null,
    val firstLine: String? = null,
    val todoCount: Int = 0,
    val todoStateJson: String? = null,
    /** `recordings.transcriptRev` the result was made from. */
    val inputRev: Int = 0,
    /** Hash of the notes (moments/memo) the result was made from; null = none sent. */
    val inputNotesHash: String? = null,
    val isPrimary: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val hasResult: Boolean get() = resultJson != null

    companion object {
        const val STATE_PENDING = "PENDING"
        const val STATE_RUNNING = "RUNNING"
        const val STATE_DONE = "DONE"
        const val STATE_FAILED = "FAILED"
        const val MAX_PER_RECORDING = 8
    }
}

/** User summary template (§6.2). Deleting only hides it. */
@Entity(tableName = "summary_templates")
data class SummaryTemplateEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val icon: String = "notes",
    val instructions: String,
    /** JSON string array of section headings (max 8). */
    val sectionsJson: String = "[]",
    /** "" = same as transcript. */
    val language: String = "",
    val includeMindmap: Boolean = true,
    val sortOrder: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val deletedAtMs: Long? = null,
) {
    companion object {
        const val MAX_TEMPLATES = 30
        const val MAX_NAME = 40
        const val MAX_INSTRUCTIONS = 2000
        const val MAX_SECTIONS = 8
        const val MAX_SECTION = 30
    }
}

/** Time bookmark / memo / photo (§6.3). Exactly one of recordingId / sessionId is set. */
@Entity(
    tableName = "moments",
    indices = [Index(value = ["recordingId"]), Index(value = ["sessionId"])],
    foreignKeys = [ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)],
)
data class MomentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long? = null,
    val sessionId: Long? = null,
    /** Audio position (ms). */
    val tMs: Long,
    val text: String? = null,
    /** Relative to filesDir (`attachments/…`). */
    val photoPath: String? = null,
    val photoText: String? = null,
    /** [ORIGIN_LIVE] | [ORIGIN_PLAYBACK] | [ORIGIN_AUTO]. */
    val origin: String,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    companion object {
        const val ORIGIN_LIVE = "LIVE"
        const val ORIGIN_PLAYBACK = "PLAYBACK"
        const val ORIGIN_AUTO = "AUTO"
        const val MAX_PHOTOS = 30
    }
}

/** An in-progress or recoverable in-app recording (§5.3). */
@Entity(tableName = "recorder_sessions")
data class RecorderSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** [STATE_RECORDING] | [STATE_PAUSED] | [STATE_FINALIZING] | [STATE_DONE]. */
    val state: String,
    /** ADTS stream in filesDir/recorder/. */
    val partPath: String,
    /** MediaStore item created with IS_PENDING=1 during finalization. */
    val pendingUri: String? = null,
    val sampleCount: Long = 0,
    val startedAtMs: Long,
    val pausedTotalMs: Long = 0,
    /** Photo capture in flight (position + temp file) so an activity re-creation still gets the result. */
    val pendingCaptureJson: String? = null,
    val title: String? = null,
    /** Recording row created on finalization. */
    val resultRecordingId: Long? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    companion object {
        const val STATE_RECORDING = "RECORDING"
        const val STATE_PAUSED = "PAUSED"
        const val STATE_FINALIZING = "FINALIZING"
        const val STATE_DONE = "DONE"
    }
}

/** Overlay correction of one utterance (§6.4). wordStart = -1: whole text of a word-less transcript. */
@Entity(
    tableName = "transcript_edits",
    primaryKeys = ["recordingId", "wordStart"],
    foreignKeys = [ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)],
)
data class TranscriptEditEntity(
    val recordingId: Long,
    val wordStart: Int,
    val text: String? = null,
    val speaker: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    /** `user` / `glossary` / `ai` — where an accepted overlay edit came from. */
    @ColumnInfo(defaultValue = "'user'") val origin: String = "user",
)

/** Read-only polished text of one utterance (Phase 2). */
@Entity(
    tableName = "polished_utterances",
    primaryKeys = ["recordingId", "wordStart"],
    foreignKeys = [ForeignKey(entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE)],
)
data class PolishedUtteranceEntity(
    val recordingId: Long,
    val wordStart: Int,
    val text: String,
    val sourceHash: String,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/** Glossary (Phase 2 UI; Gemini vocabulary + bridge hints). */
@Entity(tableName = "glossary_terms", indices = [Index(value = ["term"], unique = true)])
data class GlossaryTermEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val term: String,
    /** Newline separated mis-hearings. */
    val misheard: String? = null,
    val note: String? = null,
    val pinned: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/** Multi-recording Ask conversation (Phase 2). */
@Entity(tableName = "ask_threads")
data class AskThreadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val scopeJson: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ask_thread_messages",
    indices = [Index(value = ["threadId"])],
    foreignKeys = [ForeignKey(entity = AskThreadEntity::class, parentColumns = ["id"], childColumns = ["threadId"], onDelete = ForeignKey.CASCADE)],
)
data class AskThreadMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val threadId: Long,
    val role: String,
    val text: String,
    val citationsJson: String? = null,
    val provider: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/** Recordings whose excerpts were sent for a message (deleting one deletes the exchange, §6.7). */
@Entity(
    tableName = "ask_thread_sources",
    primaryKeys = ["messageId", "recordingId"],
    indices = [Index(value = ["recordingId"])],
    foreignKeys = [ForeignKey(entity = AskThreadMessageEntity::class, parentColumns = ["id"], childColumns = ["messageId"], onDelete = ForeignKey.CASCADE)],
)
data class AskThreadSourceEntity(
    val messageId: Long,
    val recordingId: Long,
    val cited: Boolean = false,
)

/** In-app virtual folder (Phase 2). */
@Entity(tableName = "collections")
data class CollectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val color: String? = null,
    val sortOrder: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * What happens to tables holding a `recordingId` when a recording is purged (§7.4). [PURGED] rows are deleted;
 * [KEPT] rows stay on purpose. A unit test fails when an entity with `recordingId` is in neither list.
 */
object TombstoneTables {
    val PURGED = listOf("speaker_aliases", "ask_messages", "highlights", "summaries", "moments", "transcript_edits", "polished_utterances", "speaker_voice", "correction_guesses", "diarize_jobs")

    /** Deleted through their message (the question/answer pair whose excerpt included the recording). */
    const val ASK_THREAD_SOURCES = "ask_thread_sources"

    val KEPT = mapOf(
        "cost_ledger" to "billing history must stay on the monthly total",
        "scan_ledger" to "prevents re-ingesting (and re-billing) the deleted audio",
        ASK_THREAD_SOURCES to "removed together with the messages it points to",
    )
}
