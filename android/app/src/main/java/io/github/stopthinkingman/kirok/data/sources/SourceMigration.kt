package io.github.stopthinkingman.kirok.data.sources

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.prefs.AppSettings

/**
 * Pure part of the DataStore → Room folder migration (V3_PLAUD_PLAN.md §3.5). The cut-offs are exactly the v2
 * activation times (`max(since, install)`), so which files are auto-processed does not change.
 */
object SourceMigration {
    fun plan(s: AppSettings, nowMs: Long, safName: (String) -> String = ::defaultSafName): List<WatchSourceEntity> {
        val out = mutableListOf<WatchSourceEntity>()
        val seen = mutableSetOf<String>()
        for (f in s.watchFolders) {
            val n = FolderRules.normalize(f)
            if (n.isEmpty() || !seen.add("W:" + n.lowercase())) continue
            val since = s.watchFolderSince.entries.firstOrNull { FolderRules.normalize(it.key).equals(n, true) }?.value
            out += WatchSourceEntity(
                kind = WatchSourceEntity.KIND_MEDIASTORE, mode = WatchSourceEntity.MODE_WATCH,
                volume = WatchSourceEntity.VOLUME_PRIMARY, relativePath = n, displayName = n.trimEnd('/').substringAfterLast('/'),
                cutoffMs = maxOf(since ?: s.installTimestampMs, s.installTimestampMs),
                cutoffPreset = WatchSourceEntity.PRESET_INSTALL, autoProcess = true, createdAtMs = nowMs,
            )
        }
        for (f in s.excludedFolders) {
            val n = FolderRules.normalize(f)
            if (n.isEmpty() || !seen.add("X:" + n.lowercase())) continue
            out += WatchSourceEntity(
                kind = WatchSourceEntity.KIND_MEDIASTORE, mode = WatchSourceEntity.MODE_EXCLUDE,
                volume = WatchSourceEntity.VOLUME_PRIMARY, relativePath = n, displayName = n.trimEnd('/').substringAfterLast('/'),
                cutoffMs = s.installTimestampMs, cutoffPreset = WatchSourceEntity.PRESET_INSTALL, createdAtMs = nowMs,
            )
        }
        for (u in s.safTreeUris.distinct()) {
            out += WatchSourceEntity(
                kind = WatchSourceEntity.KIND_SAF, treeUri = u, displayName = safName(u), recursive = false,
                cutoffMs = maxOf(s.safSince[u] ?: s.installTimestampMs, s.installTimestampMs),
                cutoffPreset = WatchSourceEntity.PRESET_INSTALL, createdAtMs = nowMs,
            )
        }
        return out
    }

    /** `sourceId` / `contentTimeMs` back-fill for a v2 row; null when nothing changes. */
    fun backfill(row: RecordingEntity, sources: List<WatchSourceEntity>): RecordingEntity? {
        val src = row.sourceId ?: SourceRules.forRow(sources, row.relativePath, row.volume, row.mediaUri)?.id
        val content = row.contentTimeMs ?: listOfNotNull(row.dateAddedSec.takeIf { it > 0 }?.times(1000), row.recordedAtMs)
            .minOrNull()
        if (src == row.sourceId && content == row.contentTimeMs) return null
        return row.copy(sourceId = src, contentTimeMs = content)
    }

    fun defaultSafName(uri: String): String = runCatching {
        java.net.URLDecoder.decode(uri.replace("+", "%2B"), "UTF-8").substringAfterLast('/').substringAfterLast(':').ifBlank { "폴더" }
    }.getOrDefault("폴더")
}
