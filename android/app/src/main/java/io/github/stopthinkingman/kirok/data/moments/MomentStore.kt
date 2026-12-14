package io.github.stopthinkingman.kirok.data.moments

import android.net.Uri
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.MomentEntity

class TooManyPhotos : IllegalStateException("사진은 녹음당 최대 ${MomentEntity.MAX_PHOTOS}장입니다")

/** Bookmarks, notes and photos at a time position (§6.3). Exactly one of recordingId / sessionId is set. */
class MomentStore(private val db: AppDatabase, private val photos: PhotoStore, private val ocr: PhotoTextReader) {
    private val dao get() = db.moments()

    fun observe(recordingId: Long) = dao.observe(recordingId)
    fun observeSession(sessionId: Long) = dao.observeSession(sessionId)

    suspend fun mark(recordingId: Long?, sessionId: Long?, tMs: Long, text: String?, origin: String): Long {
        require((recordingId == null) != (sessionId == null)) { "exactly one owner" }
        return dao.insert(MomentEntity(recordingId = recordingId, sessionId = sessionId, tMs = tMs.coerceAtLeast(0), text = text?.trim()?.take(500)?.ifBlank { null }, origin = origin))
    }

    suspend fun setText(id: Long, text: String?) {
        dao.get(id)?.let { dao.update(it.copy(text = text?.trim()?.take(500)?.ifBlank { null })) }
    }

    suspend fun attachPhoto(recordingId: Long?, sessionId: Long?, tMs: Long, source: Uri, deleteSource: Boolean, origin: String): Long? {
        val existing = if (recordingId != null) dao.list(recordingId) else dao.listSession(sessionId!!)
        if (existing.count { it.photoPath != null } >= MomentEntity.MAX_PHOTOS) throw TooManyPhotos()
        val rel = photos.save(source, recordingId, sessionId, deleteSource) ?: return null
        val text = ocr.read(photos.file(rel))
        return dao.insert(MomentEntity(recordingId = recordingId, sessionId = sessionId, tMs = tMs.coerceAtLeast(0), photoPath = rel, photoText = text, origin = origin))
    }

    suspend fun delete(id: Long) {
        val m = dao.get(id) ?: return
        photos.delete(m.photoPath)
        dao.delete(id)
    }

    /** Recorder finished: moments and photo files move from the session to the recording. */
    suspend fun moveSession(sessionId: Long, recordingId: Long) {
        val map = photos.moveSession(sessionId, recordingId)
        dao.listSession(sessionId).forEach { m -> m.photoPath?.let { dao.update(m.copy(photoPath = map(it))) } }
        dao.moveSession(sessionId, recordingId)
    }
}
