package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.db.RecordingEntity

/**
 * Restored rows without their audio on this device (BACKUP_PLAN §3.1 B1, §3.4 B4, §3.5 B5). `kirok-restored://<key>`
 * satisfies the unique `mediaUri` index and no content provider can open it; every place that opens audio checks
 * [isPlaceholder] first.
 */
object RestoredAudio {
    const val SCHEME = "kirok-restored"
    private const val PREFIX = "$SCHEME://"

    const val MISSING_REASON = "원본 오디오가 이 기기에 없습니다. 오디오를 연결하거나 백업에서 받아 주세요."
    const val MISSING_LABEL = "원본 오디오 없음"

    fun placeholder(key: String): String = PREFIX + key

    fun isPlaceholder(uri: String?): Boolean = uri != null && uri.startsWith("$SCHEME:")

    fun isPlaceholder(r: RecordingEntity): Boolean = isPlaceholder(r.mediaUri)

    /**
     * B4: a restored row points at [candidate] only when that very file, read now, hashes to the row's `audioSha256`.
     * Name/size matches are never enough; legacy rows without a SHA are never relinked. [hash] returns null when the
     * file cannot be read. Returns true when [repoint] stuck.
     */
    fun relink(row: RecordingEntity, candidate: String, hash: (String) -> String?, repoint: (Long, String) -> Boolean): Boolean {
        val sha = row.audioSha256?.takeIf { BackupFormat.isHash(it) } ?: return false
        if (!isPlaceholder(row) || isPlaceholder(candidate)) return false
        val actual = runCatching { hash(candidate) }.getOrNull() ?: return false
        if (actual != sha) return false
        return repoint(row.id, candidate)
    }

    /** SQL for [relink]'s repoint: only while the row still holds its placeholder (never steals a relinked row). */
    const val REPOINT_SQL = "UPDATE recordings SET mediaUri = ?, updatedAtMs = ? WHERE id = ? AND mediaUri LIKE 'kirok-restored:%'"
}
