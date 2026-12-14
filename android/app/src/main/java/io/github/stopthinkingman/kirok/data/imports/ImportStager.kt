package io.github.stopthinkingman.kirok.data.imports

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.util.MediaUris
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Prepares files for the import confirmation sheet (§6.11).
 *  - Shared (share sheet): the grant is temporary, so each stream is copied at once to `filesDir/imports/<uuid>.<ext>`
 *    while hashing, with the §9.2 limits applied during the copy. Nothing is inserted until the user confirms.
 *  - Picked (multi-file picker): referenced, not copied (a persistable grant is possible).
 */
class ImportStager(private val context: Context, private val db: AppDatabase) {
    private val resolver = context.contentResolver
    val dir: File get() = File(context.filesDir, ImportRules.DIR).apply { mkdirs() }

    suspend fun stageShared(uris: List<Uri>): ImportBatch = withContext(Dispatchers.IO) {
        val items = mutableListOf<ImportItem>()
        val rejected = mutableListOf<Pair<String, ImportRules.Reject>>()
        uris.drop(ImportRules.MAX_FILES).forEach { rejected += (it.lastPathSegment ?: "파일") to ImportRules.Reject.TOO_MANY }
        for (uri in uris.take(ImportRules.MAX_FILES)) {
            // Scheme/authority first: our own provider or file:// is not even queried.
            val bad = ImportRules.checkUri(uri.scheme, uri.authority, context.packageName)
            if (bad != null) { rejected += ImportRules.displayName(uri.lastPathSegment) to bad; continue }
            val meta = meta(uri)
            val name = ImportRules.displayName(meta.first ?: uri.lastPathSegment)
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            if (!ImportRules.accepts(mime, name)) {
                rejected += name to ImportRules.Reject.MIME; continue
            }
            val ext = ImportRules.extension(name, mime)
            val file = File(dir, ImportRules.storedName(UUID.randomUUID().toString(), ext))
            val copied = try {
                resolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { out -> ImportRules.copy(input, out, freeBytes = { dir.usableSpace }) }
                } ?: throw ImportRules.CopyFailed(ImportRules.Reject.UNREADABLE)
            } catch (e: ImportRules.CopyFailed) {
                file.delete(); rejected += name to e.reason; continue
            } catch (e: Exception) {
                file.delete(); rejected += name to ImportRules.Reject.UNREADABLE; continue
            }
            val fileUri = Uri.fromFile(file)
            val duration = durationMs(fileUri)
            if (duration <= 0) { file.delete(); rejected += name to ImportRules.Reject.NOT_AUDIO; continue }
            val existing = db.recordings().findBySha(copied.sha256)
            // A live duplicate needs no copy; a deleted one keeps it (re-importing repoints the row to this copy).
            if (existing != null && existing.deletedAtMs == null) file.delete()
            items += ImportItem(
                uri = fileUri.toString(), name = name, mimeType = mime?.takeIf(ImportRules::mimeAllowed) ?: "audio/$ext",
                sizeBytes = copied.bytes, durationMs = duration, sha256 = copied.sha256, isCopy = true,
                existingId = existing?.id, existingDeleted = existing?.deletedAtMs != null,
            )
        }
        ImportBatch(items, rejected)
    }

    /** Picker results: metadata only (hash happens on commit, as before). */
    suspend fun stagePicked(uris: List<Uri>): ImportBatch = withContext(Dispatchers.IO) {
        val items = mutableListOf<ImportItem>()
        val rejected = mutableListOf<Pair<String, ImportRules.Reject>>()
        uris.drop(ImportRules.MAX_FILES).forEach { rejected += (it.lastPathSegment ?: "파일") to ImportRules.Reject.TOO_MANY }
        for (uri in uris.take(ImportRules.MAX_FILES)) {
            val (rawName, size) = meta(uri)
            val name = ImportRules.displayName(rawName ?: uri.lastPathSegment)
            runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val duration = durationMs(uri)
            if (duration <= 0) { rejected += name to ImportRules.Reject.NOT_AUDIO; continue }
            val existing = db.recordings().findByUri(MediaUris.canonical(uri.toString()))
            items += ImportItem(
                uri = uri.toString(), name = name, mimeType = resolver.getType(uri) ?: "audio/mp4", sizeBytes = size,
                durationMs = duration, sha256 = null, isCopy = false,
                existingId = existing?.id, existingDeleted = existing?.deletedAtMs != null,
            )
        }
        ImportBatch(items, rejected)
    }

    /**
     * v3.1 §2.7 device index: MediaStore files, referenced (never copied, URI in canonical form). Length re-read when
     * MediaStore had none, SHA computed (list-only needs it too), existing matches filled. Rules: [io.github.stopthinkingman.kirok.data.index.IndexImport].
     */
    suspend fun stageIndexed(
        files: List<io.github.stopthinkingman.kirok.data.index.IndexedAudio>,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): io.github.stopthinkingman.kirok.data.index.IndexImport.Staged = withContext(Dispatchers.IO) {
        val port = object : io.github.stopthinkingman.kirok.data.index.IndexImport.Port {
            override fun durationMs(uri: String) = this@ImportStager.durationMs(Uri.parse(uri))
            override fun hash(uri: String) = runCatching {
                resolver.openInputStream(Uri.parse(uri))?.use { io.github.stopthinkingman.kirok.util.Hashing.sha256Hex(it) }
            }.getOrNull()
            override suspend fun findByUri(uri: String) = db.recordings().findByUri(MediaUris.canonical(uri))
            override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
                db.recordings().findByLocation(volume, relativePath, displayName, sizeBytes)
            override suspend fun findBySha(sha: String) = db.recordings().findBySha(sha)
        }
        io.github.stopthinkingman.kirok.data.index.IndexImport.stage(files, port, onProgress, cancelled)
    }

    /** Cancel: copies are removed, picker grants given back (nothing was inserted). */
    suspend fun discard(batch: ImportBatch) = withContext(Dispatchers.IO) {
        batch.items.forEach { item ->
            if (item.isCopy) fileOf(item.uri)?.delete()
            else if (item.existingId == null) runCatching {
                resolver.releasePersistableUriPermission(Uri.parse(item.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    /** App start: remove copies no recording references (cancelled / crashed shares). */
    suspend fun cleanupOrphans(nowMs: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        val files = dir.listFiles()?.map { it.name to it.lastModified() } ?: return@withContext
        if (files.isEmpty()) return@withContext
        val referenced = db.recordings().allRows().mapNotNull { ImportRules.importedName(it.mediaUri) }.toSet()
        ImportRules.orphans(files, referenced, nowMs).forEach { File(dir, it).delete() }
    }


    fun copiesBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    private fun fileOf(uri: String): File? {
        val name = ImportRules.importedName(uri) ?: return null
        return File(dir, name)
    }

    private fun meta(uri: Uri): Pair<String?, Long> = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val s = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) } ?: 0L
                n to s
            }
        }
    }.getOrNull() ?: (null to 0L)

    companion object {
        /** Tombstone purge: the copy is ours (not "the original"), so it goes with the recording. */
        fun deleteCopy(context: Context, mediaUri: String) {
            val name = ImportRules.importedName(mediaUri) ?: return
            File(File(context.filesDir, ImportRules.DIR), name).delete()
        }
    }

    private fun durationMs(uri: Uri): Long = runCatching {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(context, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }
    }.getOrDefault(0L)
}
