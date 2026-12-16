package io.github.stopthinkingman.kirok.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** A locally stored speaker voice profile (v0.4.1 voice fingerprint). Created only from user actions. */
@Entity(
    tableName = "voice_profiles",
    indices = [Index(value = ["name"], unique = true)],
)
data class VoiceProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    @ColumnInfo(defaultValue = "0") val isSelf: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/** One enrolled voice sample (L2-normalized embedding blobs, max 8 per profile). */
@Entity(
    tableName = "voice_samples",
    indices = [Index(value = ["profileId"])],
    foreignKeys = [ForeignKey(
        entity = VoiceProfileEntity::class,
        parentColumns = ["id"],
        childColumns = ["profileId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class VoiceSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val profileId: Long,
    val modelId: String,
    val dim: Int,
    val vector: ByteArray,
    /** "mic" | "call" */
    val channel: String,
    val speechMs: Long,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/** Speaker vector of one recording, with the match decision used for audit/candidate chips. */
@Entity(
    tableName = "speaker_voice",
    primaryKeys = ["recordingId", "speaker"],
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class,
        parentColumns = ["id"],
        childColumns = ["recordingId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class SpeakerVoiceEntity(
    val recordingId: Long,
    val speaker: String,
    val modelId: String,
    val vector: ByteArray,
    val channel: String,
    val speechMs: Long,
    val consistency: Double,
    val matchedProfileId: Long? = null,
    val score: Double? = null,
    /** "auto" | "candidate" | "none" | "rejected" | "unreliable" */
    val decision: String,
    val createdAtMs: Long = System.currentTimeMillis(),
)
