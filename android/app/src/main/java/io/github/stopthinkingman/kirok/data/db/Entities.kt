package io.github.stopthinkingman.kirok.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.RecordingType
import kotlinx.serialization.Serializable

@Entity(
    tableName = "recordings",
    indices = [
        Index(value = ["mediaUri"], unique = true),
        Index(value = ["audioSha256"]),
        Index(value = ["state"]),
        Index(value = ["deletedAtMs"]),
        Index(value = ["sourceId"]),
        Index(value = ["collectionId"]),
        Index(value = ["relativePath", "displayName"]),
    ],
)
/** @Serializable only for the backup row codec (column names = property names); Room ignores it. */
@Serializable
data class RecordingEntity(
    @PrimaryKey(autoGenerate = true) override val id: Long = 0,
    val mediaUri: String,
    val displayName: String,
    val relativePath: String? = null,
    val mimeType: String = "audio/mp4",
    val source: RecordingSource,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSec: Long,
    val audioSha256: String? = null,
    val counterpart: String? = null,
    val recordedAtMs: Long? = null,
    override val state: RecordingState,
    override val stateReason: String? = null,
    /** Automatic queue entries must still satisfy current folder rules. Explicit requests bypass them. */
    val autoEligible: Boolean = true,
    // Summary
    val title: String? = null,
    val type: RecordingType? = null,
    val summaryTemplate: RecordingType = RecordingType.AUTO,
    val summaryProvider: String? = null,
    val includeMindmap: Boolean? = null,
    val summaryJson: String? = null,
    val summaryText: String? = null,
    val summaryFirstLine: String? = null,
    val todoCount: Int = 0,
    val bridgeJobId: String? = null,
    // Transcript
    val transcriptText: String? = null,
    val transcriptJson: String? = null,
    val diarized: Boolean = false,
    // Resume bookkeeping (Gemini)
    override val interactionId: String? = null,
    override val remoteFileName: String? = null,
    override val attempts: Int = 0,
    val costMicros: Long = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    override val updatedAtMs: Long = System.currentTimeMillis(),
    // ---- v2 (MIGRATION_1_2)
    /** Tombstone: hidden from every list; the row stays so detection never re-imports (and re-bills) it. */
    override val deletedAtMs: Long? = null,
    @ColumnInfo(defaultValue = "0") val starred: Boolean = false,
    val starredAtMs: Long? = null,
    val userNote: String? = null,
    /** User renamed the title: a re-summary keeps it. */
    @ColumnInfo(defaultValue = "0") val titleEdited: Boolean = false,
    /** Newline separated, at most [Tags.MAX]. */
    val tags: String? = null,
    // ---- v3 (MIGRATION_2_3)
    /** Governing `watch_sources` row (index only, no FK: removing a source never deletes recordings). */
    val sourceId: Long? = null,
    /** Earliest known content time (§4.3), re-checked by the upload gate. */
    val contentTimeMs: Long? = null,
    /** MediaStore volume; URIs stay in the canonical `external` form ([io.github.stopthinkingman.kirok.util.MediaUris]). */
    val volume: String? = null,
    /** Bumped on every transcript correction (summaries remember the rev they were made from). */
    @ColumnInfo(defaultValue = "0") val transcriptRev: Int = 0,
    val collectionId: Long? = null,
    @ColumnInfo(defaultValue = "0") val askExcluded: Boolean = false,
    /** Non-primary summaries, moment notes and photo text, for full-text search. */
    val searchExtra: String? = null,
) : QueueRow {
    override val hasTranscript: Boolean get() = transcriptText != null
}

object Tags {
    const val MAX = 10
    const val MAX_LEN = 30

    fun parse(raw: String?): List<String> =
        raw?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()

    fun encode(tags: List<String>): String? =
        tags.map { it.trim().removePrefix("#").take(MAX_LEN) }.filter { it.isNotEmpty() }.distinct().take(MAX)
            .joinToString("\n").ifEmpty { null }
}

val RecordingEntity.tagList: List<String> get() = Tags.parse(tags)

/**
 * Listed under "미처리 · 건너뜀" with a manual "처리하기" action: filtered out (SKIPPED) or held as
 * DETECTED because the audio predates the install (copied/restored old recordings).
 */
val RecordingEntity.awaitsManualProcessing: Boolean
    get() = awaitsManualProcessing(state, autoEligible)

internal fun awaitsManualProcessing(state: RecordingState, autoEligible: Boolean): Boolean =
    state == RecordingState.SKIPPED || (state == RecordingState.DETECTED && !autoEligible)

/** Full-text index over the recording's titles, transcript and summary (FTS4, external content). */
@Fts4(contentEntity = RecordingEntity::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "recordings_fts")
data class RecordingFtsEntity(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowId: Long,
    val displayName: String,
    val title: String?,
    val counterpart: String?,
    val transcriptText: String?,
    val summaryText: String?,
    val userNote: String?,
    val searchExtra: String?,
)

@Entity(
    tableName = "ask_messages",
    indices = [Index(value = ["recordingId"])],
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class,
        parentColumns = ["id"],
        childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class AskMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    /** "user" | "assistant" */
    val role: String,
    val text: String,
    val citationsJson: String? = null,
    val provider: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
    }
}

@Entity(
    tableName = "highlights",
    indices = [Index(value = ["recordingId"])],
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class,
        parentColumns = ["id"],
        childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class HighlightEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val createdAtMs: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "speaker_aliases",
    primaryKeys = ["recordingId", "speaker"],
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class,
        parentColumns = ["id"],
        childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class SpeakerAliasEntity(
    val recordingId: Long,
    val speaker: String,
    val alias: String,
    @androidx.room.ColumnInfo(defaultValue = "'user'") val origin: String = "user",
    val profileId: Long? = null,
    /**
     * The app gave this name by itself. [origin] does not say so: a name of the user becomes 'voice' too once its voice is
     * learned. Set only where the app names a speaker; every row whose history is unknown (before v0.11.0, older backups)
     * has the default, and counts as the user's.
     */
    @androidx.room.ColumnInfo(defaultValue = "0") val byApp: Boolean = false,
) {
    /** A name the user gave, or may have given: nothing the app does by itself may change or drop it. */
    val byUser: Boolean get() = alias.isNotBlank() && !byApp && origin != "ai"
}

@Entity(tableName = "cost_ledger", indices = [Index(value = ["monthKey"]), Index(value = ["recordingId"])])
data class CostLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    val monthKey: String,
    val audioMs: Long,
    val costMicros: Long,
    val interactionId: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)
