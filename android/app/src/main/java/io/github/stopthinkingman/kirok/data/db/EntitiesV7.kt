package io.github.stopthinkingman.kirok.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * v0.11.0: on-device speaker separation of a transcript that came back without speakers. One row per recording; a new
 * transcription replaces it. Device state only: never in a backup, purged with the recording.
 */
@Entity(
    tableName = "diarize_jobs",
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class,
        parentColumns = ["id"],
        childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class DiarizeJobEntity(
    @PrimaryKey val recordingId: Long,
    /** WAIT_MODEL | WAIT_CHARGE | WAIT_FOREGROUND | QUEUED | RUNNING | DONE | SKIPPED | FAILED */
    val state: String,
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    /** Reason code of a wait, skip or failure. */
    val reason: String? = null,
    /** The user pressed the button: never holds the summary and may run where the automatic run stays away. */
    @ColumnInfo(defaultValue = "0") val manual: Boolean = false,
    /** Word count and timing hash of the transcript the job was made for: another transcript drops the result. */
    val transcriptKey: String? = null,
    /** The summary waits for this job until [summaryReleased], at the latest [holdUntilMs]. */
    @ColumnInfo(defaultValue = "0") val holdSummary: Boolean = false,
    @ColumnInfo(defaultValue = "0") val summaryReleased: Boolean = false,
    val holdUntilMs: Long? = null,
    /** When the transcript was ready: a job that has not started 30 minutes later releases the summary. */
    val createdAtMs: Long = System.currentTimeMillis(),
    /** "다시 나누기": separate a transcript that has speakers already, into this many people. 0: a first separation. */
    @ColumnInfo(defaultValue = "0") val people: Int = 0,
    /** The revision of the transcript that first carried the speakers it has now. A later run that fails keeps it. */
    val speakersRev: Int? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/** For the screens only; everything that writes goes through [io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs]. */
@androidx.room.Dao
interface DiarizeJobDao {
    @androidx.room.Query("SELECT * FROM diarize_jobs WHERE recordingId = :recordingId")
    fun observe(recordingId: Long): kotlinx.coroutines.flow.Flow<DiarizeJobEntity?>

    /** Recordings whose summary waits for speakers, which wait for the charger. */
    @androidx.room.Query("SELECT recordingId FROM diarize_jobs WHERE state = 'WAIT_CHARGE' AND holdSummary = 1 AND summaryReleased = 0")
    fun observeSummariesWaitingForCharge(): kotlinx.coroutines.flow.Flow<List<Long>>
}
