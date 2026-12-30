package io.github.stopthinkingman.kirok.data.repo

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.worker.Notifications
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import io.github.stopthinkingman.kirok.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One delete action shown as "N개 삭제됨 · 실행 취소". */
data class DeletedBatch(val ids: List<Long>, val blockedInProgress: Int, val label: String)

/**
 * App-wide deletion: into the trash at once, wiped after 30 days or when the user says so (V2_UX_PLAN §4.2/§4.3).
 * Lives in the app scope, so Home can show the undo of a delete started on the detail screen.
 */
class DeleteCoordinator(
    private val context: Context,
    private val repo: RecordingRepository,
    private val scope: CoroutineScope,
) {
    private val _events = MutableSharedFlow<DeletedBatch>(extraBufferCapacity = 4)
    val events: SharedFlow<DeletedBatch> = _events

    suspend fun delete(ids: Collection<Long>, label: String): DeletedBatch? {
        val r = repo.deleter.softDelete(ids)
        if (r.deleted.isEmpty()) return DeletedBatch(emptyList(), r.blockedInProgress.size, label).takeIf { r.blockedInProgress.isNotEmpty() }
        r.deleted.forEach { Notifications.cancelFor(context, it) }
        val batch = DeletedBatch(r.deleted, r.blockedInProgress.size, label)
        _events.tryEmit(batch)
        scope.launch { runCatching { deletionReachesBackups() } }
        return batch
    }

    fun undo(batch: DeletedBatch) {
        scope.launch { restore(batch.ids) }
    }

    private suspend fun cameBack(back: List<RecordingEntity>) {
        if (back.isNotEmpty()) runCatching {
            // A separation, or a summary waiting for one, that the deletion stopped.
            val separation = context.graph.separation
            separation.appOpened()
            separation.summaries.releaseDue()
        }
        if (back.any { it.state == RecordingState.QUEUED || it.state == RecordingState.RETRYING }) WorkScheduler.enqueueTranscribe(context)
        if (back.isNotEmpty()) runCatching { WorkScheduler.backupIfActive(context, context.graph.settings.current()) }
    }

    // ---- the trash

    /** Back as they were. */
    suspend fun restore(ids: Collection<Long>) = cameBack(repo.deleter.undo(ids))

    /** The web brought them back: what follows an undo. */
    suspend fun restoredOnWeb(ids: Collection<Long>) = cameBack(ids.mapNotNull { repo.get(it) }.filter { it.deletedAtMs == null })

    /** The web deleted them: nothing here shows or plays them any more. */
    suspend fun deletedOnWeb(ids: Collection<Long>) {
        ids.forEach { Notifications.cancelFor(context, it) }
        withContext(Dispatchers.Main) { context.graph.playback.closeIf(ids) }
    }

    suspend fun purgeNow(ids: Collection<Long>) = cleanup(repo.deleter.purge(ids))

    /** After 30 days. */
    suspend fun purgeExpired() = cleanup(repo.deleter.purgeExpired())

    suspend fun reviveAll(): Int = repo.deleter.reviveAll().size

    /** §6.1 트리거: the deletion reaches the backups as a tombstone, and a copy that waited for Google Drive goes. */
    private suspend fun deletionReachesBackups() {
        val g = context.graph
        // On its own: it may have to wait for an upload to stop.
        scope.launch { runCatching { g.backup.tidyDrive() } }
        WorkScheduler.backupIfActive(context, g.settings.current())
    }

    private suspend fun cleanup(purged: List<RecordingEntity>) {
        purged.forEach { Notifications.cancelFor(context, it.id) }
        val checks = context.getSharedPreferences("todo_checks", Context.MODE_PRIVATE).edit()
        purged.forEach { checks.remove("rec-${it.id}") }
        checks.apply()
        // Attached photos live in private storage; the moments rows are purged with the tombstone (§7.4).
        val photos = io.github.stopthinkingman.kirok.data.moments.PhotoStore(context)
        purged.forEach { photos.deleteAll(it.id) }
        // Files imported through the picker hold a persistable grant: give it back (MediaStore rows have none).
        // Shared files were copied into private storage: the copy is ours, not "the original" (§6.11).
        purged.forEach { io.github.stopthinkingman.kirok.data.imports.ImportStager.deleteCopy(context, it.mediaUri) }
        // Restored rows without audio hold no grant at all (kirok-restored://).
        purged.filter {
            !it.mediaUri.startsWith(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI.toString()) && !it.mediaUri.startsWith("file:") &&
                !io.github.stopthinkingman.kirok.data.backup.RestoredAudio.isPlaceholder(it.mediaUri)
        }.forEach {
            repo.deleter.releaseIfUnused(it.mediaUri) {
                runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(it.mediaUri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
        if (purged.isNotEmpty()) runCatching { deletionReachesBackups() }
    }

    companion object {
        const val UNDO_WINDOW_MS = 6_000L
    }
}
