package io.github.stopthinkingman.kirok.worker

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.sources.SourceRules
import io.github.stopthinkingman.kirok.util.MediaUris
import io.github.stopthinkingman.kirok.data.model.RecorderFilenameParser
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.data.repo.RecordingRepository
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId

data class ScanResult(val queued: Int, val skipped: Int, val unstable: Int, val bulkHeld: Int = 0, val blocked: Int = 0)

/**
 * Finds new recordings in registered folders (MediaStore query per volume + recursive SAF walk) and hands them to
 * [IngestEngine], which applies the single cut-off gate, de-duplication and the bulk cap (V3_PLAUD_PLAN.md §3–4).
 */
class RecordingDetector(
    private val context: Context,
    private val repo: RecordingRepository,
    private val settings: SettingsRepository,
    private val db: AppDatabase,
    private val log: DetectLog,
) {
    private val book = RescanBook(File(context.filesDir, "rescan.json"))
    private val mutex = Mutex()
    private val resolver: ContentResolver get() = context.contentResolver

    /** [auxiliarySaf]: also walk the trees of MEDIASTORE sources (unindexed files); periodic scans only. */
    suspend fun scan(via: ScanVia = ScanVia.APP_OPEN, stabilityDelayMs: Long = 3_000, auxiliarySaf: Boolean = false): ScanResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val s = settings.current()
            // §6.4 ①: no detection while a restore writes the DB (a restored row must never look new).
            if (!s.consentGiven || !s.sourcesMigrated || s.restoreInProgress) return@withContext ScanResult(0, 0, 0)
            val sources = db.watchSources().all().filter { it.removedAtMs == null && it.enabled }
            val candidates = queryMediaStore(sources, pending = true) + walkSaf(sources, auxiliarySaf)
            val engine = IngestEngine(port(via), probe(stabilityDelayMs))
            val r = engine.run(candidates)
            if (r.queued > 0) WorkScheduler.enqueueTranscribe(context) // one wake-up of the serial queue
            if (r.bulkHeld > 0) {
                // All that wait: the notification takes the place of the one before.
                val held = db.recordings().observeWithReason(ArrivalCap.REASON).first()
                Notifications.bulkHeld(context, held.size, held.sumOf { it.durationMs })
            }
            val seen = candidates.map { if (it.fromSaf) it.uri else MediaUris.canonical(it.uri) }.toSet()
            if (book.afterScan(r.left, seen, System.currentTimeMillis())) WorkScheduler.recheckUnfinished(context)
            settings.markScan()
            ScanResult(r.queued, r.skipped + r.held, r.unstable, r.bulkHeld, r.blocked)
        }
    }

    private fun port(via: ScanVia) = object : IngestEngine.Port {
        override suspend fun migrated() = settings.current().sourcesMigrated
        override suspend fun sources() = db.watchSources().all()
        override suspend fun settings() = settings.current()
        override suspend fun findByUri(uri: String) = repo.findByUri(uri)
        override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
            db.recordings().findByLocation(volume, relativePath, displayName, sizeBytes)
        override suspend fun findBySha(sha: String) = repo.findBySha(sha)
        override suspend fun ledger(uri: String) = db.scanLedger().get(uri)
        override suspend fun putLedger(e: ScanLedgerEntity) = db.scanLedger().upsert(e)
        override suspend fun insert(e: RecordingEntity) = repo.insert(e)
        override suspend fun arrivals(sinceMs: Long) = db.recordings().arrivals(sinceMs)
        override fun readAgain(uri: String, lastReadMs: Long) = book.readAgain(uri, lastReadMs, System.currentTimeMillis())
        override fun found(id: Long, fileMs: Long) = log.put(DetectLog.Entry(id, fileMs, System.currentTimeMillis(), via))
    }

    private fun probe(stabilityDelayMs: Long) = object : IngestEngine.Probe {
        override suspend fun stable(sizes: Map<String, Long>): Set<String> {
            val first = sizes.keys.associateWith { sample(Uri.parse(it)) }
            delay(stabilityDelayMs)
            val now = System.currentTimeMillis()
            return sizes.filter { (uri, listed) -> StabilityCheck.complete(listed, first.getValue(uri), sample(Uri.parse(uri)), now) }.keys
        }
        override fun durationMs(uri: String) = readDurationMs(Uri.parse(uri))
        override fun mediaTimeMs(uri: String) = readMediaTimeMs(Uri.parse(uri))
        override fun hash(uri: String) = runCatching { hash(Uri.parse(uri)) }.getOrNull()
        override suspend fun silent(uri: String, durationMs: Long) = SilenceCheck.silent(context, uri, durationMs)
    }

    /**
     * Manual import (file picker): user explicitly chose it, so it is queued regardless of filters. Picking a
     * deleted recording again is an explicit wish: its tombstone is revived and queued (SKIPPED → QUEUED).
     */
    suspend fun import(uri: Uri): Long = withContext(Dispatchers.IO) {
        // Review 2/3 P1: one path with the share/index imports. The committer re-hashes *this* URI right before any
        // revive, repoints the deleted row to it, and only then queues — a tombstone found by SHA is never revived at
        // its old URI (which may now hold other audio), and a failed read/repoint revives and queues nothing.
        var name = uri.lastPathSegment ?: "audio"
        var size = 0L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    cur.getStringOrNull(OpenableColumns.DISPLAY_NAME)?.let { name = it }
                    size = cur.getLongOrZero(OpenableColumns.SIZE)
                }
            }
        }
        val item = io.github.stopthinkingman.kirok.data.imports.ImportItem(
            uri = uri.toString(), name = name, mimeType = resolver.getType(uri) ?: "audio/mp4", sizeBytes = size,
            durationMs = readDurationMs(uri), sha256 = null, isCopy = false,
            reviveApproved = true, // the user picked this exact file: an explicit wish to bring it back
        )
        io.github.stopthinkingman.kirok.data.imports.ImportCommitter(commitPort()).commit(item, queue = true, template = null)
    }

    suspend fun importItem(
        item: io.github.stopthinkingman.kirok.data.imports.ImportItem, queue: Boolean, template: io.github.stopthinkingman.kirok.data.model.RecordingType?,
        enqueue: Boolean = true,
    ): Long = withContext(Dispatchers.IO) {
        io.github.stopthinkingman.kirok.data.imports.ImportCommitter(commitPort()).commit(item, queue, template, enqueue = enqueue)
    }

    private fun commitPort() = object : io.github.stopthinkingman.kirok.data.imports.ImportCommitter.Port {
        override suspend fun findByUri(uri: String) = repo.findByUri(uri)
        override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
            db.recordings().findByLocation(volume, relativePath, displayName, sizeBytes)
        override suspend fun findBySha(sha: String) = repo.findBySha(sha)
        override fun takePermission(uri: String) {
            runCatching { resolver.takePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        override fun hash(uri: String) = hash(Uri.parse(uri))
        override suspend fun insert(e: RecordingEntity) = repo.insert(e)
        override suspend fun transition(id: Long, to: RecordingState, reason: String?) { repo.transition(id, to, reason) }
        override fun enqueueTranscribe() = WorkScheduler.enqueueTranscribe(context)
        override fun dropCopy(key: String) { runCatching { java.io.File(Uri.parse(key).path!!).delete() } }
        override suspend fun repoint(id: Long, key: String) = runCatching { repo.update(id) { it.copy(mediaUri = key) } }.getOrNull() != null
        override suspend fun revive(e: RecordingEntity) = reviveIfDeleted(e)
    }

    private suspend fun reviveIfDeleted(e: RecordingEntity): Long {
        if (e.deletedAtMs == null) return e.id
        // Still in the trash: back as it was. One that was never transcribed is now, as asked.
        if (!RecordingDeleter.isPurged(e)) {
            context.graph.deletes.restore(listOf(e.id))
            val back = repo.get(e.id)?.takeIf { it.transcriptText == null && it.state in setOf(RecordingState.DETECTED, RecordingState.SKIPPED) } ?: return e.id
            repo.transition(back.id, RecordingState.QUEUED, "다시 가져온 녹음") { it.copy(autoEligible = false) }
                ?.let { WorkScheduler.enqueueTranscribe(context) }
            return e.id
        }
        val revived = repo.deleter.revive(listOf(e.id)).firstOrNull() ?: return e.id
        repo.transition(revived.id, RecordingState.QUEUED, "다시 가져온 녹음") { it.copy(autoEligible = false) }
            ?.let { WorkScheduler.enqueueTranscribe(context) }
        return e.id
    }

    /** [pending]: also files another app has not released yet; the engine leaves them out and looks again later. */
    private fun queryMediaStore(sources: List<WatchSourceEntity>, pending: Boolean = false): List<IngestCandidate> {
        val watch = sources.filter { it.kind == WatchSourceEntity.KIND_MEDIASTORE && !it.isExclude && it.relativePath != null }
        if (watch.isEmpty()) return emptyList()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.MIME_TYPE, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.IS_PENDING, MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.VOLUME_NAME,
        )
        val folders = watch.map { SettingsRepository.normalizeFolder(it.relativePath!!) }.filter { it.isNotEmpty() }.distinct()
        val folderClause = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
        // Coarse pre-filter only (the earliest cut-off of any source); IngestGate decides per file.
        val minCutoffSec = watch.minOf { it.cutoffMs } / 1000
        val selection = (if (pending) "" else "${MediaStore.Audio.Media.IS_PENDING} = 0 AND ") +
            "${MediaStore.Audio.Media.DATE_ADDED} >= ? AND ($folderClause)"
        val args = arrayOf(minCutoffSec.toString()) + folders.map { "$it%" }
        val out = mutableListOf<IngestCandidate>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection,
                Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Audio.Media.DATE_ADDED} DESC")
                    if (pending) putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                },
                null,
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getLong(cur.getColumnIndexOrThrow(MediaStore.Audio.Media._ID))
                    val modifiedSec = cur.getLongOrZero(MediaStore.Audio.Media.DATE_MODIFIED)
                    out += IngestCandidate(
                        uri = Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString()).toString(),
                        displayName = cur.getStringOrNull(MediaStore.Audio.Media.DISPLAY_NAME) ?: "audio-$id",
                        relativePath = cur.getStringOrNull(MediaStore.Audio.Media.RELATIVE_PATH),
                        volume = cur.getStringOrNull(MediaStore.Audio.Media.VOLUME_NAME),
                        mimeType = cur.getStringOrNull(MediaStore.Audio.Media.MIME_TYPE),
                        sizeBytes = cur.getLongOrZero(MediaStore.Audio.Media.SIZE),
                        durationMs = cur.getLongOrZero(MediaStore.Audio.Media.DURATION),
                        dateAddedMs = cur.getLongOrZero(MediaStore.Audio.Media.DATE_ADDED) * 1000,
                        modifiedMs = modifiedSec.takeIf { it > 0 }?.times(1000),
                        isPending = cur.getLongOrZero(MediaStore.Audio.Media.IS_PENDING) != 0L,
                    )
                }
            }
        } // SecurityException when READ_MEDIA_AUDIO is not granted → nothing found
        return out
    }

    private suspend fun walkSaf(sources: List<WatchSourceEntity>, auxiliary: Boolean): List<IngestCandidate> {
        val out = mutableListOf<IngestCandidate>()
        for (src in sources) {
            val treeStr = src.treeUri ?: continue
            if (src.kind == WatchSourceEntity.KIND_MEDIASTORE && !auxiliary) continue
            if (src.isExclude) continue
            val tree = Uri.parse(treeStr)
            val result = runCatching {
                SafWalker.walk(DocumentsContract.getTreeDocumentId(tree), src.recursive, safLister(tree))
            }.getOrElse { SafWalker.Result(emptyList(), truncated = true, error = it) }
            db.watchSources().get(src.id)?.let {
                db.watchSources().update(it.copy(lastScanMs = System.currentTimeMillis(), lastError = result.error?.let { e -> e.javaClass.simpleName }))
            }
            for (d in result.files) {
                val loc = SourceRules.fileLocation(tree.authority, d.docId)
                out += IngestCandidate(
                    uri = DocumentsContract.buildDocumentUriUsingTree(tree, d.docId).toString(),
                    displayName = d.name,
                    relativePath = loc?.second,
                    volume = loc?.first,
                    mimeType = d.mime?.takeIf { it.startsWith("audio/") },
                    sizeBytes = d.sizeBytes,
                    durationMs = 0,
                    dateAddedMs = null,
                    modifiedMs = d.modifiedMs.takeIf { it > 0 },
                    fromSaf = true,
                )
            }
        }
        return out
    }

    private fun safLister(tree: Uri) = SafWalker.Lister { docId ->
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val list = mutableListOf<SafWalker.Doc>()
        resolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null, null, null,
        )?.use { cur ->
            while (cur.moveToNext()) {
                val id = cur.getStringOrNull(DocumentsContract.Document.COLUMN_DOCUMENT_ID) ?: continue
                val mime = cur.getStringOrNull(DocumentsContract.Document.COLUMN_MIME_TYPE)
                list += SafWalker.Doc(
                    docId = id,
                    name = cur.getStringOrNull(DocumentsContract.Document.COLUMN_DISPLAY_NAME) ?: id,
                    mime = mime,
                    sizeBytes = cur.getLongOrZero(DocumentsContract.Document.COLUMN_SIZE),
                    modifiedMs = cur.getLongOrZero(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    isDir = mime == SafWalker.DIR_MIME,
                )
            }
        }
        list
    }

    /** Live listing of files a source's cut-off keeps out ("넣지 않은 파일 보기", §4.5). Nothing is stored. */
    suspend fun blockedFiles(source: WatchSourceEntity, limit: Int = 300): List<Pair<IngestCandidate, IngestGate.BlockReason>> =
        withContext(Dispatchers.IO) {
            val s = settings.current()
            val probeSource = source.copy(enabled = true)
            val cands = if (source.kind == WatchSourceEntity.KIND_MEDIASTORE) {
                queryMediaStore(listOf(source.copy(cutoffMs = 0)))
            } else {
                walkSaf(listOf(source), auxiliary = true)
            }
            cands.mapNotNull { c ->
                if (repo.findByUri(MediaUris.canonical(c.uri)) != null) return@mapNotNull null
                val parsed = RecorderFilenameParser.parse(c.displayName, c.relativePath)
                val v = IngestGate.evaluate(
                    IngestGate.FileTimes(c.dateAddedMs, c.modifiedMs, parsed.recordedAt?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()),
                    probeSource, s.installTimestampMs, true,
                )
                (v as? IngestGate.Verdict.Block)?.let { c to it.reason }
            }.take(limit)
        }

    /** Metadata-only dry run for the past cut-off sheet: files at/after [cutoffMs] not yet in the list (no hashing). */
    suspend fun dryRun(source: WatchSourceEntity): List<IngestCandidate> = withContext(Dispatchers.IO) {
        val s = settings.current()
        val confirmed = source.copy(cutoffConfirmedAtMs = source.cutoffConfirmedAtMs ?: System.currentTimeMillis(), enabled = true)
        // Both origins the scanner uses (MediaStore + the auxiliary SAF walk of the same folder): a file only the SAF
        // walk sees must be in the preview, or it could never be approved (and is then held, never auto-queued).
        val cands = if (source.kind == WatchSourceEntity.KIND_MEDIASTORE) {
            IngestPreview.merge(queryMediaStore(listOf(confirmed)), if (confirmed.treeUri != null) walkSaf(listOf(confirmed), auxiliary = true) else emptyList())
        } else walkSaf(listOf(confirmed), auxiliary = true)
        cands.filter { c ->
            if (repo.findByUri(if (c.fromSaf) c.uri else MediaUris.canonical(c.uri)) != null) return@filter false
            val parsed = RecorderFilenameParser.parse(c.displayName, c.relativePath)
            IngestGate.evaluate(
                IngestGate.FileTimes(c.dateAddedMs, c.modifiedMs, parsed.recordedAt?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()),
                confirmed, s.installTimestampMs, true,
            ) is IngestGate.Verdict.Admit
        }.map { it.copy(uri = if (it.fromSaf) it.uri else MediaUris.canonical(it.uri)) }
    }

    private fun currentSize(uri: Uri): Long = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLongOrZero(OpenableColumns.SIZE) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    /** From the file itself where that costs nothing: the listing of a file that is being written is behind. */
    private fun sample(uri: Uri): StabilityCheck.Sample {
        if (uri.authority == MediaStore.AUTHORITY) runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { fd ->
                val st = Os.fstat(fd.fileDescriptor)
                return StabilityCheck.Sample(st.st_size, st.st_mtime * 1000)
            }
        }
        return StabilityCheck.Sample(currentSize(uri))
    }

    private fun readMediaTimeMs(uri: Uri): Long? = runCatching {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(context, uri)
            MediaDates.parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
        }
    }.getOrNull()

    fun readDurationMs(uri: Uri): Long = runCatching {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(context, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }
    }.getOrDefault(0L)

    private fun hash(uri: Uri): String =
        resolver.openInputStream(uri)?.use { Hashing.sha256Hex(it) } ?: error("cannot open $uri")
}

private fun Cursor.getStringOrNull(col: String): String? =
    getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getString(it) }

private fun Cursor.getLongOrZero(col: String): Long =
    getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) } ?: 0L
