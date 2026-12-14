package io.github.stopthinkingman.kirok.data.moments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Attached photos (§6.3): shrunk to 2048 px on the long edge, re-encoded JPEG 85, **all EXIF removed** (location
 * included), stored privately under `filesDir/attachments/<recordingId | s-sessionId>/`. Never shared storage, never
 * uploaded (text recognition is on-device).
 */
class PhotoStore(private val context: Context) {
    companion object {
        const val MAX_EDGE = 2048
        const val QUALITY = 85
        fun dirName(recordingId: Long?, sessionId: Long?) = recordingId?.toString() ?: "s-$sessionId"
        fun scale(w: Int, h: Int, max: Int = MAX_EDGE): Pair<Int, Int> {
            val long = maxOf(w, h)
            if (long <= max) return w to h
            val f = max.toDouble() / long
            return maxOf(1, Math.round(w * f).toInt()) to maxOf(1, Math.round(h * f).toInt())
        }
    }

    private val root get() = File(context.filesDir, "attachments")

    fun file(relative: String) = File(root, relative)

    /** Returns the stored path relative to `filesDir/attachments`, or null when the image cannot be read. */
    suspend fun save(source: Uri, recordingId: Long?, sessionId: Long?, deleteSource: Boolean): String? = withContext(Dispatchers.IO) {
        val r = context.contentResolver
        val rotation = runCatching {
            r.openInputStream(source)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        }.getOrDefault(0)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        r.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return@withContext null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
        val decoded = r.openInputStream(source)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@withContext null
        val (w, h) = scale(decoded.width, decoded.height)
        val matrix = Matrix().apply {
            postScale(w.toFloat() / decoded.width, h.toFloat() / decoded.height)
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        val bmp = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        val bytes = ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, it); it.toByteArray() }
        if (bmp !== decoded) bmp.recycle()
        decoded.recycle()
        val clean = JpegSanitizer.strip(bytes) ?: return@withContext null
        val rel = dirName(recordingId, sessionId) + "/" + UUID.randomUUID() + ".jpg"
        val f = file(rel)
        f.parentFile?.mkdirs()
        f.writeBytes(clean)
        if (deleteSource) runCatching { r.delete(source, null, null) }.recoverCatching { File(source.path ?: "").delete() }
        rel
    }

    fun delete(relative: String?) {
        relative ?: return
        runCatching { file(relative).delete() }
    }

    /** Removes every attachment of a purged recording (or abandoned session). */
    fun deleteAll(recordingId: Long?, sessionId: Long? = null) {
        runCatching { File(root, dirName(recordingId, sessionId)).deleteRecursively() }
    }

    /** A finished live session hands its folder to the new recording. Returns the path mapping old → new. */
    fun moveSession(sessionId: Long, recordingId: Long): (String) -> String {
        val from = File(root, dirName(null, sessionId))
        val to = File(root, dirName(recordingId, null))
        if (from.exists()) {
            to.mkdirs()
            from.listFiles()?.forEach { it.renameTo(File(to, it.name)) }
            from.deleteRecursively()
        }
        return { p -> if (p.startsWith(dirName(null, sessionId) + "/")) dirName(recordingId, null) + "/" + p.substringAfter('/') else p }
    }
}
