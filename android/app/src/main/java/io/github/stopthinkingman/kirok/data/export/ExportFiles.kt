package io.github.stopthinkingman.kirok.data.export

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Temporary export files under `cacheDir/exports/`, shared through the app's FileProvider. */
object ExportFiles {
    private const val DIR = "exports"
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private val seq = AtomicLong(0L)

    fun authority(context: Context) = "${context.packageName}.files"

    fun dir(context: Context): File = File(context.cacheDir, DIR).apply { mkdirs() }

    fun write(context: Context, name: String, bytes: ByteArray): File =
        File(dir(context), ExportShareRules.sanitizedFileName(name)).apply { writeBytes(bytes) }

    /**
     * Writes [bytes] into a unique subdirectory under `cacheDir/exports/` using the clean [displayName]
     * as the actual file name, so `FileProvider` exposes the exact name and extension to receivers
     * (like KakaoTalk) without timestamp prefixes or query parameters.
     */
    fun writeUnique(context: Context, displayName: String, bytes: ByteArray): File =
        writeUniqueIn(dir(context), displayName, bytes)

    internal fun writeUniqueIn(exportsRoot: File, displayName: String, bytes: ByteArray): File {
        val safeName = ExportShareRules.sanitizedFileName(displayName)
        val folder = File(exportsRoot, "${System.currentTimeMillis()}-${seq.incrementAndGet()}").apply { mkdirs() }
        return File(folder, safeName).apply { writeBytes(bytes) }
    }

    fun uriFor(context: Context, file: File): Uri = FileProvider.getUriForFile(context, authority(context), file)

    /**
     * Builds an `ACTION_SEND` intent for a single file stream (`EXTRA_STREAM` only, never `EXTRA_TEXT`),
     * with `ClipData` and `FLAG_GRANT_READ_URI_PERMISSION` bound so Android Sharesheet and receivers
     * (including KakaoTalk) receive read access cleanly.
     */
    internal fun buildShareFileIntent(context: Context, file: File, mime: String, subject: String): Intent? {
        if (!file.isFile || file.length() <= 0L) return null
        val uri = uriFor(context, file)
        val resolvedMime = ExportShareRules.shareFileMime(file.name, mime)
        val cleanSubject = subject.trim()
        val label = cleanSubject.ifEmpty { file.name }
        return Intent(Intent.ACTION_SEND).apply {
            type = resolvedMime
            putExtra(Intent.EXTRA_STREAM, uri)
            if (cleanSubject.isNotEmpty()) {
                putExtra(Intent.EXTRA_SUBJECT, cleanSubject)
                putExtra(Intent.EXTRA_TITLE, cleanSubject)
            }
            clipData = ClipData(label, arrayOf(resolvedMime), ClipData.Item(uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Builds an `ACTION_SEND` intent for inline plain text (`EXTRA_TEXT` only, never `EXTRA_STREAM`). */
    internal fun buildShareTextIntent(text: String, subject: String): Intent? {
        if (text.isBlank()) return null
        val cleanSubject = subject.trim()
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text.trimEnd())
            if (cleanSubject.isNotEmpty()) {
                putExtra(Intent.EXTRA_SUBJECT, cleanSubject)
                putExtra(Intent.EXTRA_TITLE, cleanSubject)
            }
        }
    }

    internal fun buildChooserIntent(context: Context, send: Intent, title: String = "공유"): Intent =
        Intent.createChooser(send, title).apply {
            send.clipData?.let { clip ->
                if (clipData == null) clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (findActivity(context) == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun shareFile(context: Context, file: File, mime: String, subject: String): Boolean {
        val send = buildShareFileIntent(context, file, mime, subject) ?: return false
        return launchChooser(context, send)
    }

    fun shareText(context: Context, text: String, subject: String): Boolean {
        val send = buildShareTextIntent(text, subject) ?: return false
        return launchChooser(context, send)
    }

    private fun launchChooser(context: Context, send: Intent): Boolean = try {
        context.startActivity(buildChooserIntent(context, send))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private tailrec fun findActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }

    /** Deletes exports (files and isolated subdirectories) older than a day (called at app start). */
    fun cleanup(context: Context, nowMs: Long = System.currentTimeMillis()) {
        cleanupDir(File(context.cacheDir, DIR), nowMs)
    }

    internal fun cleanupDir(exportsRoot: File, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            exportsRoot.listFiles()?.forEach { entry ->
                val latestMs = if (entry.isDirectory) {
                    entry.listFiles()?.maxOfOrNull { it.lastModified() } ?: entry.lastModified()
                } else entry.lastModified()
                if (nowMs - latestMs > MAX_AGE_MS) entry.deleteRecursively()
            }
        }
    }
}
