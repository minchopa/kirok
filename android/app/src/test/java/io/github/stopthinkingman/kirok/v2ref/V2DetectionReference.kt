package io.github.stopthinkingman.kirok.v2ref

// FROZEN copy of the v2 (pre-v3) detection rules, kept only as a reference for SourceMigratorTest:
// "the same files are auto-processed after the folder migration". Do not edit.

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.model.ParsedRecordingName
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import java.time.ZoneId

data class V2Candidate(
    val uri: String,
    val displayName: String,
    val relativePath: String?,
    val mimeType: String?,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSec: Long,
    val isPending: Boolean = false,
    /** MediaStore DATE_MODIFIED (seconds); 0 = unknown. */
    val dateModifiedSec: Long = 0,
    val safTree: String? = null,
)

sealed interface V2Decision {
    data object Queue : V2Decision
    data class Skip(val reasonKo: String, val autoEligible: Boolean = true) : V2Decision
    /**
     * Stays DETECTED (never auto-queued, never billed) but can be processed manually: audio that
     * appeared after install yet was recorded/modified before it (copied or restored old recordings).
     */
    data class Hold(val reasonKo: String) : V2Decision
    data class Ignore(val reason: String) : V2Decision
}

/** Pure filtering rules for auto-processing (billing-accident prevention). */
object V2DetectionFilter {
    fun mayUpload(row: RecordingEntity, s: AppSettings): Boolean {
        if (!row.autoEligible) return true
        val since = if (row.relativePath == null) {
            val tree = s.safTreeUris.firstOrNull { row.mediaUri.startsWith(it.trimEnd('/') + "/document/") }
                ?: return false
            s.safSince[tree] ?: s.installTimestampMs
        } else {
            if (!FolderRules.isWatched(row.relativePath, s.watchFolders, s.excludedFolders)) return false
            s.folderActiveSinceMs(row.relativePath)
        }
        return row.dateAddedSec * 1000 >= since
    }


    /** Folder match without exclusions (kept for callers that only know the watch list). */
    fun matchesFolder(relativePath: String?, folders: List<String>): Boolean =
        FolderRules.isWatched(relativePath, folders.map(SettingsRepository::normalizeFolder), emptyList())

    const val HOLD_PRE_INSTALL_REASON = "설치 이전에 녹음된 파일(복사/복원) · 직접 선택하면 처리합니다"
    const val HOLD_BEFORE_FOLDER_REASON = "폴더를 켜기 전에 있던 파일 · 직접 선택하면 처리합니다"

    fun decide(
        c: V2Candidate,
        parsed: ParsedRecordingName,
        s: AppSettings,
        fromSaf: Boolean = false,
        zone: ZoneId = ZoneId.systemDefault(),
    ): V2Decision {
        if (c.isPending) return V2Decision.Ignore("pending")
        if (c.sizeBytes <= 0) return V2Decision.Ignore("empty")
        if (!fromSaf && !FolderRules.isWatched(c.relativePath, s.watchFolders, s.excludedFolders)) return V2Decision.Ignore("folder")
        if (s.installTimestampMs > 0 && c.dateAddedSec * 1000 < s.installTimestampMs) {
            return V2Decision.Skip("설치 이전 녹음 · 직접 선택하면 처리합니다", autoEligible = false)
        }
        if (s.installTimestampMs > 0 && v2RecordedBeforeInstall(c, parsed, s.installTimestampMs, zone)) {
            // Newly added to MediaStore, but the audio itself is old (bulk copy / backup restore):
            // never bill it automatically.
            return V2Decision.Hold(HOLD_PRE_INSTALL_REASON)
        }
        // A folder switched on later: what it already contained must not be billed in one go (§3.4).
        val activeSince = if (fromSaf) s.safSince[c.safTree] ?: s.installTimestampMs else s.folderActiveSinceMs(c.relativePath)
        if (c.dateAddedSec * 1000 < activeSince) {
            return V2Decision.Hold(HOLD_BEFORE_FOLDER_REASON)
        }
        if (c.durationMs < s.minDurationSec * 1000L) {
            return V2Decision.Skip("${s.minDurationSec}초 미만 녹음이라 자동 처리에서 제외했습니다")
        }
        if (parsed.source == RecordingSource.CALL && !s.autoCall) {
            return V2Decision.Skip("통화 녹음 자동 처리가 꺼져 있습니다")
        }
        if (parsed.source == RecordingSource.VOICE && !s.autoVoice) {
            return V2Decision.Skip("음성 녹음 자동 처리가 꺼져 있습니다")
        }
        return V2Decision.Queue
    }
}

/** True when the filename timestamp or DATE_MODIFIED (when known) predates the install. */
internal fun v2RecordedBeforeInstall(c: V2Candidate, parsed: ParsedRecordingName, installMs: Long, zone: ZoneId): Boolean {
    val recordedMs = parsed.recordedAt?.atZone(zone)?.toInstant()?.toEpochMilli()
    if (recordedMs != null && recordedMs < installMs) return true
    if (c.dateModifiedSec > 0 && c.dateModifiedSec * 1000 < installMs) return true
    return false
}

