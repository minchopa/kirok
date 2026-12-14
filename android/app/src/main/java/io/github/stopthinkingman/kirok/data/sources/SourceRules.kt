package io.github.stopthinkingman.kirok.data.sources

import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.folders.FolderRules

/**
 * Which registered source governs a file (V3_PLAUD_PLAN.md §3.3). Exactly one source governs: the most specific
 * (longest path) wins, EXCLUDE wins ties, and a paused source does **not** hand over to its parent. MEDIASTORE
 * wins over SAF for the same place (SAF candidates are only matched against SAF trees).
 */
object SourceRules {
    const val PRIMARY = WatchSourceEntity.VOLUME_PRIMARY

    /** MediaStore reports `external_primary` for internal storage; v2 sources have no volume. */
    fun sameVolume(sourceVolume: String?, fileVolume: String?): Boolean {
        val a = sourceVolume ?: PRIMARY
        val b = fileVolume ?: PRIMARY
        return a.equals(b, ignoreCase = true)
    }

    private fun key(p: String) = FolderRules.normalize(p).lowercase()

    /** Governing MEDIASTORE source for a MediaStore file; null when none (or an EXCLUDE rule wins). */
    fun governingMediaStore(sources: List<WatchSourceEntity>, relativePath: String?, volume: String?): WatchSourceEntity? {
        if (relativePath.isNullOrBlank()) return null
        val path = key(relativePath)
        val matching = sources.filter {
            it.kind == WatchSourceEntity.KIND_MEDIASTORE && it.removedAtMs == null && it.relativePath != null &&
                key(it.relativePath).isNotEmpty() && path.startsWith(key(it.relativePath)) && sameVolume(it.volume, volume)
        }
        val best = matching.maxWithOrNull(
            compareBy<WatchSourceEntity> { key(it.relativePath!!).length }.thenBy { if (it.isExclude) 1 else 0 },
        ) ?: return null
        return if (best.isExclude) null else best
    }

    /** Governing SAF source for a document URI built from a registered tree. */
    fun governingSaf(sources: List<WatchSourceEntity>, documentUri: String): WatchSourceEntity? =
        sources.filter { it.kind == WatchSourceEntity.KIND_SAF && it.removedAtMs == null && it.treeUri != null }
            .filter { documentUri.startsWith(it.treeUri!!.trimEnd('/') + "/document/") }
            .maxByOrNull { it.treeUri!!.length }

    /** Resolves the source of a stored recording row (used when `sourceId` is missing). */
    fun forRow(sources: List<WatchSourceEntity>, relativePath: String?, volume: String?, mediaUri: String): WatchSourceEntity? =
        governingMediaStore(sources, relativePath, volume) ?: governingSaf(sources, mediaUri)

    /** Tree document id `primary:Recordings/Call` or `1234-ABCD:Music` → (volume, RELATIVE_PATH). */
    fun locationFromTreeDocId(authority: String?, docId: String?): Pair<String, String>? {
        if (authority != "com.android.externalstorage.documents" || docId == null || ':' !in docId) return null
        val vol = docId.substringBefore(':')
        val rel = FolderRules.normalize(docId.substringAfter(':'))
        val volume = if (vol == "primary") PRIMARY else vol.lowercase()
        return volume to rel
    }

    /** Document id of a file (`primary:Recordings/Call/a.m4a`) → (volume, folder RELATIVE_PATH "Recordings/Call/"). */
    fun fileLocation(authority: String?, docId: String?): Pair<String, String>? {
        if (docId == null || '/' !in docId.substringAfter(':', "")) {
            // File directly at the volume root has an empty RELATIVE_PATH: not a useful match key.
            return null
        }
        return locationFromTreeDocId(authority, docId.substringBeforeLast('/'))
    }

    /** Would a new MediaStore source at (volume, path) be covered by an existing WATCH source ("이미 등록된 폴더에 포함됩니다")? */
    fun coveredBy(sources: List<WatchSourceEntity>, volume: String, relativePath: String): WatchSourceEntity? =
        sources.firstOrNull {
            it.kind == WatchSourceEntity.KIND_MEDIASTORE && !it.isExclude && it.removedAtMs == null && it.relativePath != null &&
                sameVolume(it.volume, volume) && key(relativePath).startsWith(key(it.relativePath))
        }
}
