package io.github.stopthinkingman.kirok.data.folders

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** One audio file row read from MediaStore (pure data, aggregated by [FolderScanner.aggregate]). */
data class AudioRow(
    val relativePath: String,
    val displayName: String,
    val dateAddedSec: Long,
    val durationMs: Long,
    val isRecording: Boolean,
)

data class FolderFile(val name: String, val durationMs: Long, val dateAddedSec: Long)

data class FolderInfo(
    /** Normalized `RELATIVE_PATH` ("Recordings/Call/"). */
    val path: String,
    val count: Int,
    val latestAddedSec: Long,
    val totalDurationMs: Long,
    val isRecordingFolder: Boolean,
    /** Newest first, at most [FolderScanner.RECENT_FILES]. */
    val recent: List<FolderFile> = emptyList(),
) {
    val name: String get() = FolderRules.displayName(path)
}

/** A folder picked with the system picker that could not be mapped to MediaStore (SD card, cloud…). */
data class SafFolderInfo(val uri: String, val name: String, val count: Int, val latestModifiedSec: Long, val accessible: Boolean)

/**
 * Lists every audio folder on the device (V2_UX_PLAN §3.2). Unlike the detector query this has no install-time /
 * minimum-length filter, and since ContentResolver rejects `GROUP BY` on API 30+, rows are aggregated in the app.
 */
class FolderScanner(private val context: Context) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val _folders = MutableStateFlow<List<FolderInfo>?>(null)
    val folders: StateFlow<List<FolderInfo>?> = _folders

    suspend fun refresh(): List<FolderInfo> = withContext(Dispatchers.IO) {
        aggregate(queryAll()).also { _folders.value = it }
    }

    private fun queryAll(): List<AudioRow> {
        val projection = arrayOf(
            MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.IS_RECORDING,
        )
        val out = mutableListOf<AudioRow>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, "${MediaStore.Audio.Media.IS_PENDING} = 0", null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val path = c.str(MediaStore.Audio.Media.RELATIVE_PATH) ?: continue
                    out += AudioRow(
                        relativePath = path,
                        displayName = c.str(MediaStore.Audio.Media.DISPLAY_NAME).orEmpty(),
                        dateAddedSec = c.long(MediaStore.Audio.Media.DATE_ADDED),
                        durationMs = c.long(MediaStore.Audio.Media.DURATION),
                        isRecording = c.long(MediaStore.Audio.Media.IS_RECORDING) != 0L,
                    )
                }
            }
        } // SecurityException without READ_MEDIA_AUDIO → empty
        return out
    }

    /** Counts direct children (one level, like the detector's SAF query). */
    suspend fun safInfo(treeUri: String): SafFolderInfo = withContext(Dispatchers.IO) {
        val tree = Uri.parse(treeUri)
        val name = runCatching { DocumentsContract.getTreeDocumentId(tree).substringAfter(':').substringAfterLast('/') }
            .getOrNull()?.ifEmpty { null } ?: (tree.lastPathSegment ?: treeUri)
        runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            var count = 0
            var latest = 0L
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.str(DocumentsContract.Document.COLUMN_MIME_TYPE)?.startsWith("audio/") != true) continue
                    count++
                    latest = maxOf(latest, c.long(DocumentsContract.Document.COLUMN_LAST_MODIFIED) / 1000)
                }
            } ?: error("no access")
            SafFolderInfo(treeUri, name, count, latest, accessible = true)
        }.getOrElse { SafFolderInfo(treeUri, name, 0, 0, accessible = false) }
    }

    companion object {
        const val RECENT_FILES = 5

        fun aggregate(rows: List<AudioRow>): List<FolderInfo> =
            rows.groupBy { FolderRules.normalize(it.relativePath) }
                .filterKeys { it.isNotEmpty() }
                .map { (path, files) ->
                    FolderInfo(
                        path = path,
                        count = files.size,
                        latestAddedSec = files.maxOf { it.dateAddedSec },
                        totalDurationMs = files.sumOf { it.durationMs.coerceAtLeast(0) },
                        isRecordingFolder = FolderRules.isRecordingFolder(
                            path, files.size, files.count { it.isRecording },
                            files.count { FolderRules.looksLikeRecorderName(it.displayName) },
                        ),
                        recent = files.sortedByDescending { it.dateAddedSec }.take(RECENT_FILES)
                            .map { FolderFile(it.displayName, it.durationMs, it.dateAddedSec) },
                    )
                }
                .sortedWith(compareByDescending<FolderInfo> { it.latestAddedSec }.thenBy { it.path })

        /** Folders to show: scanned ones plus the two defaults and every configured rule (even with 0 files). */
        fun withConfigured(scanned: List<FolderInfo>, s: AppSettings): List<FolderInfo> {
            val known = scanned.map { it.path.lowercase() }.toSet()
            val extra = (AppSettings.DEFAULT_FOLDERS + s.watchFolders + s.excludedFolders)
                .map(FolderRules::normalize).filter { it.isNotEmpty() && it.lowercase() !in known }
                .distinctBy { it.lowercase() }
                .map { FolderInfo(it, 0, 0, 0, isRecordingFolder = FolderRules.isRecordingFolder(it, 0, 0, 0)) }
            return scanned + extra
        }

        /**
         * Maps a tree picked with `OpenDocumentTree` on internal storage (`primary:Recordings/Call`) to a MediaStore
         * `RELATIVE_PATH` ("Recordings/Call/"). Null for SD cards / cloud providers (kept as SAF trees).
         */
        fun relativePathFromTree(authority: String?, treeDocumentId: String?): String? {
            if (authority != "com.android.externalstorage.documents") return null
            val id = treeDocumentId ?: return null
            if (!id.startsWith("primary:")) return null
            val rel = id.removePrefix("primary:")
            return FolderRules.normalize(rel).ifEmpty { null }
        }
    }
}

private fun Cursor.str(col: String): String? = getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getString(it) }
private fun Cursor.long(col: String): Long = getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) } ?: 0L
