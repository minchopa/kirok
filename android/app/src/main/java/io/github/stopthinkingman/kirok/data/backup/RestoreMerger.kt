package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.Tags

/**
 * The merge table (BACKUP_PLAN §6.3), one recording as a whole. Restoring never deletes local data and never
 * overrides a local transcript; "overwrite" does not exist (on an empty device, merge = full restore).
 */
object RestoreMerger {
    enum class Action {
        /** No local row: insert (normalized). */
        INSERT,
        /** No local row, backup row is a tombstone: insert the tombstone as is. */
        INSERT_TOMBSTONE,
        /** Local row wins ("이미 있는 녹음"). */
        SKIP_EXISTS,
        /** Local row is a tombstone: deletion wins. */
        SKIP_DELETED,
        /** Local live row without transcript, backup has one: fill content, keep the local file link. */
        FILL,
        /** Local tombstone + "삭제한 녹음도 되살리기": fill content and clear `deletedAtMs`. */
        REVIVE,
        /** Local row has a billed transcription in flight (`interactionId`): never touched. */
        SKIP_IN_FLIGHT,
    }

    fun decide(backup: RecordingEntity, backupTombstone: Boolean, local: RecordingEntity?, reviveDeleted: Boolean): Action {
        if (local == null) return if (backupTombstone) Action.INSERT_TOMBSTONE else Action.INSERT
        if (local.deletedAtMs != null) return if (!backupTombstone && reviveDeleted) Action.REVIVE else Action.SKIP_DELETED
        if (local.transcriptText != null || backupTombstone || backup.transcriptText == null) return Action.SKIP_EXISTS
        if (local.interactionId != null) return Action.SKIP_IN_FLIGHT
        return Action.FILL
    }

    /**
     * Columns of a local row kept by [Action.FILL] / [Action.REVIVE]: the link to this device's file and its identity. What
     * the user wrote here stays as well, see [fill]; only where that is empty the backup's comes in.
     */
    val KEEP_LOCAL = setOf(
        "id", "mediaUri", "sourceId", "volume", "relativePath", "displayName", "sizeBytes", "durationMs", "dateAddedSec",
        "mimeType", "audioSha256", "source", "createdAtMs", "remoteFileName",
    )

    /** The local row after taking the backup's content ([normalizedBackup] already went through [RestoreNormalizer]). */
    fun fill(local: RecordingEntity, normalizedBackup: RecordingEntity, revive: Boolean): RecordingEntity = normalizedBackup.copy(
        id = local.id, mediaUri = local.mediaUri, sourceId = local.sourceId, volume = local.volume, relativePath = local.relativePath,
        displayName = local.displayName, sizeBytes = local.sizeBytes, durationMs = local.durationMs, dateAddedSec = local.dateAddedSec,
        mimeType = local.mimeType, audioSha256 = local.audioSha256 ?: normalizedBackup.audioSha256, source = local.source,
        createdAtMs = local.createdAtMs,
        // The orphan sweep still deletes a remote upload of the local row.
        remoteFileName = local.remoteFileName,
        title = if (local.titleEdited) local.title else normalizedBackup.title ?: local.title,
        titleEdited = local.titleEdited || normalizedBackup.titleEdited,
        userNote = local.userNote?.takeIf { it.isNotBlank() } ?: normalizedBackup.userNote,
        tags = local.tags?.takeIf { Tags.parse(it).isNotEmpty() } ?: normalizedBackup.tags,
        starred = local.starred || normalizedBackup.starred,
        starredAtMs = if (local.starred) local.starredAtMs else normalizedBackup.starredAtMs,
        collectionId = local.collectionId ?: normalizedBackup.collectionId,
        askExcluded = local.askExcluded || normalizedBackup.askExcluded,
        interactionId = null, bridgeJobId = null, attempts = 0,
        deletedAtMs = if (revive) null else local.deletedAtMs,
    )

    /**
     * Tables whose local rows stay as well: they need no transcript to be written. The columns tell whether a row of the
     * backup is one that is here already. The other tables belong to a transcript, which this recording does not have.
     */
    val KEEP_ROWS = mapOf(
        "moments" to listOf("tMs", "text", "origin", "createdAtMs"),
        "highlights" to listOf("startMs", "endMs", "text", "createdAtMs"),
        "ask_messages" to listOf("role", "text", "createdAtMs"),
    )
}
