package io.github.stopthinkingman.kirok.data.backup

import kotlinx.serialization.Serializable
import java.io.File

/**
 * `filesDir/gdrive/state.json` (GDRIVE_BACKUP_PLAN §4.2): the in-flight resumable upload (text archive and audio) and
 * audio hashes that must never be retried. Session URIs live only in this app-private file and are never logged.
 */
@Serializable
data class DriveBackupState(
    val pending: PendingArchive? = null,
    val audioPending: PendingAudio? = null,
    val skip: Map<String, String> = emptyMap(),
) {
    @Serializable
    data class PendingArchive(
        val file: String,
        val name: String,
        val size: Long,
        val seq: Long,
        val fingerprint: String,
        val sessionUri: String? = null,
        val createdMs: Long = 0L,
        val recordings: Int = 0,
        /** Drive folder the session was started in; a session whose folder is no longer the live root is dropped. */
        val parent: String? = null,
        /**
         * Encryption the pending file was written with (null = written by an older build: unknown, so discarded). A
         * pending file whose flag or [keyId] differs from the current setting is never uploaded or resumed.
         */
        val encrypted: Boolean? = null,
        val keyId: String? = null,
    ) {
        /** True only when this pending file was written with exactly the current key setting. */
        fun matches(encryptedNow: Boolean, keyIdNow: String): Boolean = encrypted == encryptedNow && keyId == keyIdNow

        override fun toString(): String = "PendingArchive(file=$file, name=$name, size=$size, seq=$seq, encrypted=$encrypted, hasSession=${!sessionUri.isNullOrBlank()})"
    }

    @Serializable
    data class PendingAudio(
        val sha: String,
        val keyId: String,
        val size: Long,
        val sessionUri: String? = null,
        val plainSize: Long = 0L,
        /** Audio folder the session was started in (dropped when it is no longer the live audio folder). */
        val parent: String? = null,
        /** Prepared by "지금 백업" while automatic backup was off: only the next "지금 백업" goes on with it. */
        val byHand: Boolean = false,
    ) {
        override fun toString(): String = "PendingAudio(sha=$sha, keyId=$keyId, size=$size, hasSession=${!sessionUri.isNullOrBlank()})"
    }

    companion object {
        fun load(file: File): DriveBackupState = runCatching {
            if (file.isFile) BackupFormat.json.decodeFromString(serializer(), file.readText()) else DriveBackupState()
        }.getOrDefault(DriveBackupState())

        fun save(file: File, state: DriveBackupState) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(BackupFormat.json.encodeToString(serializer(), state))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }
}
