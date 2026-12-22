package io.github.stopthinkingman.kirok.data.export

/**
 * Pure sharing rules for Android Sharesheet & messenger compatibility (especially KakaoTalk).
 * Kept free of Android framework types so every boundary is JVM unit-testable.
 */
object ExportShareRules {
    /**
     * Inline `ACTION_SEND` `EXTRA_TEXT` limits.
     * KakaoTalk and Android Binder IPC become unreliable on very large `EXTRA_TEXT` payloads;
     * beyond these thresholds we fall back to sharing a `.txt` file via `EXTRA_STREAM`.
     */
    const val MAX_INLINE_TEXT_CHARS = 10_000
    const val MAX_INLINE_TEXT_BYTES = 24_576

    private const val OCTET_STREAM = "application/octet-stream"

    sealed interface TextSharePlan {
        data object Empty : TextSharePlan
        data class InlineText(val text: String, val subject: String) : TextSharePlan
        data class FileFallback(
            val bytes: ByteArray,
            val fileName: String,
            val shareMime: String,
            val subject: String,
        ) : TextSharePlan
    }

    /**
     * Decides whether plain-text export goes as inline `EXTRA_TEXT` or falls back to a `.txt` file.
     * Blank text is rejected instead of launching an empty share intent.
     */
    fun planTextShare(text: String, subject: String, fallbackFileName: String): TextSharePlan {
        if (text.isBlank()) return TextSharePlan.Empty
        val normalized = text.trimEnd()
        val cleanSubject = subject.trim()
        val bytes = normalized.toByteArray(Charsets.UTF_8)
        if (normalized.length <= MAX_INLINE_TEXT_CHARS && bytes.size <= MAX_INLINE_TEXT_BYTES) {
            return TextSharePlan.InlineText(normalized, cleanSubject)
        }
        val safeName = sanitizedFileName(fallbackFileName, "txt")
        return TextSharePlan.FileFallback(
            bytes = bytes,
            fileName = safeName,
            shareMime = shareFileMime(safeName, "text/plain"),
            subject = cleanSubject,
        )
    }

    /**
     * Resolves an `ACTION_SEND` + `EXTRA_STREAM` MIME type that matches the file's extension and
     * stays compatible with KakaoTalk and standard Android share targets:
     * - Media/document types (`image/png`, `application/pdf`, `application/zip`) keep their exact MIME.
     * - Text/document files (`.txt`, `.md`, `.srt`) use `application/octet-stream` for `EXTRA_STREAM`
     *   file sharing so KakaoTalk routes them as file attachments instead of dropping `text/markdown` /
     *   `application/x-subrip` or expecting `EXTRA_TEXT` on `text/plain`.
     */
    fun shareFileMime(fileName: String, requestedMime: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        when (ext) {
            "png" -> return "image/png"
            "jpg", "jpeg" -> return "image/jpeg"
            "webp" -> return "image/webp"
            "pdf" -> return "application/pdf"
            "zip" -> return "application/zip"
            "txt", "md", "markdown", "srt" -> return OCTET_STREAM
        }
        val normalized = requestedMime.lowercase().substringBefore(';').trim()
        if (normalized.isEmpty() || normalized == "*/*" || normalized.endsWith("/*")) return OCTET_STREAM
        if (normalized in setOf("text/plain", "text/markdown", "application/x-subrip")) return OCTET_STREAM
        return normalized
    }

    /** Ensures a single safe file name (never a path) with an extension. */
    fun sanitizedFileName(rawName: String, fallbackExt: String = "txt"): String {
        val leaf = rawName.replace('\\', '/').substringAfterLast('/')
        val clean = leaf
            .filter { !it.isISOControl() }
            .replace(Regex("[\\\\/:*?\"<>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        val ext = fallbackExt.trim().trimStart('.').ifEmpty { "txt" }
        if (clean.isEmpty()) return "녹음.$ext"
        val dot = clean.lastIndexOf('.')
        return if (dot in 1 until clean.lastIndex) clean else "$clean.$ext"
    }
}
