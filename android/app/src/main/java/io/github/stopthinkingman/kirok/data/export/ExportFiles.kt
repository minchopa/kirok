package io.github.stopthinkingman.kirok.data.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/** Temporary export files under `cacheDir/exports/`, shared through the app's FileProvider. */
object ExportFiles {
    private const val DIR = "exports"
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    fun authority(context: Context) = "${context.packageName}.files"

    fun dir(context: Context): File = File(context.cacheDir, DIR).apply { mkdirs() }

    fun write(context: Context, name: String, bytes: ByteArray): File =
        File(dir(context), name).apply { writeBytes(bytes) }

    fun uriFor(context: Context, file: File): Uri = FileProvider.getUriForFile(context, authority(context), file)

    fun shareFile(context: Context, file: File, mime: String, subject: String) {
        val uri = uriFor(context, file)
        val send = Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "공유").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun shareText(context: Context, text: String, subject: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
        context.startActivity(Intent.createChooser(send, "공유").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Deletes exports older than a day (called at app start). */
    fun cleanup(context: Context, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            File(context.cacheDir, DIR).listFiles()?.forEach { if (nowMs - it.lastModified() > MAX_AGE_MS) it.delete() }
        }
    }
}
