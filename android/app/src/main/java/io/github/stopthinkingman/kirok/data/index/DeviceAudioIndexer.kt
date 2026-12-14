package io.github.stopthinkingman.kirok.data.index

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.os.Bundle
import android.provider.MediaStore
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.util.MediaUris
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v3.1 §2.3: one MediaStore metadata query, matched against the DB in memory. Writes nothing, hashes nothing, uses no
 * network (N1). The result lives only in the caller's memory (N8: never logged or stored).
 */
class DeviceAudioIndexer(private val context: Context, private val db: AppDatabase) {
    private val resolver: ContentResolver get() = context.contentResolver

    data class Result(val items: List<IndexedAudio>, val truncated: Boolean)

    suspend fun index(): Result = withContext(Dispatchers.IO) {
        val rows = query()
        val known = KnownIndex(db.recordings().allRows().map {
            KnownRecording(it.id, it.mediaUri, it.volume, it.relativePath, it.displayName, it.sizeBytes, it.deletedAtMs != null)
        })
        val sources = db.watchSources().all().filter { it.removedAtMs == null && it.kind == WatchSourceEntity.KIND_MEDIASTORE && it.relativePath != null }
        val watch = sources.filter { !it.isExclude && it.enabled }.map { it.relativePath!! }
        val excluded = sources.filter { it.isExclude }.map { it.relativePath!! }
        Result(AudioIndex.build(rows, known, watch, excluded), rows.size >= AudioIndex.QUERY_LIMIT)
    }

    private fun query(): List<RawAudio> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.VOLUME_NAME, MediaStore.Audio.Media.MIME_TYPE, MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.IS_RECORDING, MediaStore.Audio.Media.IS_RINGTONE, MediaStore.Audio.Media.IS_NOTIFICATION,
            MediaStore.Audio.Media.IS_ALARM,
        )
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Audio.Media.IS_PENDING} = 0")
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Audio.Media.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, AudioIndex.QUERY_LIMIT)
        }
        val out = ArrayList<RawAudio>()
        // SecurityException without READ_MEDIA_AUDIO → empty (the screen shows the permission button first).
        runCatching {
            resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, args, null)?.use { c ->
                while (c.moveToNext() && out.size < AudioIndex.QUERY_LIMIT) {
                    val id = c.long(MediaStore.Audio.Media._ID)
                    out += RawAudio(
                        uri = MediaUris.canonical("content://media/external/audio/media/$id"),
                        displayName = c.str(MediaStore.Audio.Media.DISPLAY_NAME).orEmpty(),
                        relativePath = c.str(MediaStore.Audio.Media.RELATIVE_PATH),
                        volume = c.str(MediaStore.Audio.Media.VOLUME_NAME),
                        mimeType = c.str(MediaStore.Audio.Media.MIME_TYPE),
                        sizeBytes = c.long(MediaStore.Audio.Media.SIZE),
                        durationMs = c.long(MediaStore.Audio.Media.DURATION),
                        dateAddedSec = c.long(MediaStore.Audio.Media.DATE_ADDED),
                        dateModifiedSec = c.long(MediaStore.Audio.Media.DATE_MODIFIED),
                        isRecording = c.long(MediaStore.Audio.Media.IS_RECORDING) != 0L,
                        isRingtone = c.long(MediaStore.Audio.Media.IS_RINGTONE) != 0L,
                        isNotification = c.long(MediaStore.Audio.Media.IS_NOTIFICATION) != 0L,
                        isAlarm = c.long(MediaStore.Audio.Media.IS_ALARM) != 0L,
                    )
                }
            }
        }
        return out
    }

    private fun Cursor.str(col: String): String? = getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getString(it) }
    private fun Cursor.long(col: String): Long = getColumnIndex(col).takeIf { it >= 0 && !isNull(it) }?.let { getLong(it) } ?: 0L
}
