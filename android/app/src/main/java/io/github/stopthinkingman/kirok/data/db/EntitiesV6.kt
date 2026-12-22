package io.github.stopthinkingman.kirok.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** A pending/accepted/rejected correction proposal for one utterance. Never read by transcript/export/search. */
@Entity(
    tableName = "correction_guesses",
    indices = [
        Index(value = ["recordingId"]),
        Index(value = ["recordingId", "wordStart", "fromText", "toText", "nth", "source"], unique = true),
    ],
    foreignKeys = [ForeignKey(
        entity = RecordingEntity::class, parentColumns = ["id"], childColumns = ["recordingId"], onDelete = ForeignKey.CASCADE,
    )],
)
data class CorrectionGuessEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: Long,
    /** Utterance key; -1 = whole text of a word-less transcript (EffectiveTranscript.WHOLE). */
    val wordStart: Int,
    val fromText: String,
    val toText: String,
    @ColumnInfo(defaultValue = "0") val nth: Int = 0,
    /** `glossary` (M2) or `ai` (M3). */
    val source: String,
    /** M3 only. */
    val kind: String? = null,
    val confidence: String? = null,
    val reason: String? = null,
    val sourceHash: String,
    @ColumnInfo(defaultValue = "'PENDING'") val status: String = STATUS_PENDING,
    val createdAtMs: Long = System.currentTimeMillis(),
    val decidedAtMs: Long? = null,
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_ACCEPTED = "ACCEPTED"
        const val STATUS_REJECTED = "REJECTED"
        const val SOURCE_GLOSSARY = "glossary"
        const val SOURCE_AI = "ai"
    }
}

/** A suggested glossary pair observed from manual edits/replacements (no recording id is kept). */
@Entity(
    tableName = "term_suggestions",
    indices = [Index(value = ["term", "misheard"], unique = true)],
)
data class TermSuggestionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val term: String,
    val misheard: String,
    /** `edit` / `replace` / `ai` (M3). */
    val source: String,
    @ColumnInfo(defaultValue = "1") val count: Int = 1,
    @ColumnInfo(defaultValue = "'PENDING'") val status: String = STATUS_PENDING,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_ADDED = "ADDED"
        const val STATUS_REJECTED = "REJECTED"
        const val SOURCE_EDIT = "edit"
        const val SOURCE_REPLACE = "replace"
        const val SOURCE_AI = "ai"
    }
}
