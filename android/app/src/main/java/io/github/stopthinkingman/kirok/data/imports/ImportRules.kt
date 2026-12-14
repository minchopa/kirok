package io.github.stopthinkingman.kirok.data.imports

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * §6.11 / §9.2 — rules for files handed to us by other apps (share sheet) and the multi-file picker.
 * Pure: no Android types, so every check in §9.2 is a JVM unit test.
 */
object ImportRules {
    const val MAX_FILES = 20
    const val MAX_BYTES = 500L * 1024 * 1024
    /** Never fill the phone: stop copying when free space would drop below this. */
    const val MIN_FREE_BYTES = 200L * 1024 * 1024
    const val MAX_NAME = 80
    /** Copies nobody references (crashed / cancelled share) older than this are removed on start. */
    const val ORPHAN_AGE_MS = 60 * 60 * 1000L
    const val DIR = "imports"

    val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "wav", "aac", "amr", "ogg", "opus", "flac", "3gp")
    private val MIME_EXT = mapOf(
        "audio/mp4" to "m4a", "audio/x-m4a" to "m4a", "audio/m4a" to "m4a", "audio/mpeg" to "mp3", "audio/mp3" to "mp3",
        "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/aac" to "aac", "audio/amr" to "amr", "audio/3gpp" to "3gp",
        "audio/ogg" to "ogg", "application/ogg" to "ogg", "audio/opus" to "opus", "audio/flac" to "flac", "audio/x-flac" to "flac",
    )

    enum class Reject(val ko: String) {
        SCHEME("지원하지 않는 위치예요"),
        OWN_PROVIDER("이 앱의 내부 파일은 받을 수 없어요"),
        MIME("오디오 파일이 아니에요"),
        TOO_MANY("한 번에 ${MAX_FILES}개까지 받을 수 있어요"),
        TOO_LARGE("파일이 너무 커요(최대 500MB)"),
        NO_SPACE("저장 공간이 부족해요"),
        NOT_AUDIO("재생할 수 없는 파일이에요"),
        UNREADABLE("파일을 읽을 수 없어요"),
        /** v3.1 §2.7: a file without a length would be queued without a budget reservation (estimate 0). */
        NO_DURATION("길이를 읽을 수 없음"),
    }

    /** MIME allow-list of the intent filter, re-checked here because a sender can lie in the intent. */
    fun mimeAllowed(mime: String?): Boolean {
        val m = mime?.lowercase()?.substringBefore(';')?.trim() ?: return false
        return m.startsWith("audio/") || m == "application/ogg"
    }

    /** Audio MIME, or a provider that only says octet-stream / nothing for a file with an audio extension. */
    fun accepts(mime: String?, name: String?): Boolean {
        if (mimeAllowed(mime)) return true
        val m = mime?.lowercase()?.substringBefore(';')?.trim()
        if (m != null && m != "application/octet-stream") return false
        return name?.substringAfterLast('.', "")?.lowercase() in AUDIO_EXTENSIONS
    }

    /**
     * Only `content://` from another app's provider. `file://` and our own FileProvider authority are refused:
     * otherwise a third app could make us read (and upload) our own private files (confused deputy, §9.2).
     */
    fun checkUri(scheme: String?, rawAuthority: String?, ownPackage: String): Reject? {
        // `content://<userId>@<authority>/…` resolves to the same provider: compare the authority without user info.
        val authority = rawAuthority?.substringAfterLast('@')?.lowercase()?.trim()
        return checkAuthority(scheme, authority, ownPackage.lowercase())
    }

    private fun checkAuthority(scheme: String?, authority: String?, ownPackage: String): Reject? = when {
        scheme?.lowercase() != "content" -> Reject.SCHEME
        authority.isNullOrEmpty() -> Reject.SCHEME
        authority == "$ownPackage.files" || authority.startsWith("$ownPackage.") || authority == ownPackage -> Reject.OWN_PROVIDER
        else -> null
    }

    /** Display only: never used as a path. Control characters and path parts are stripped, length capped. */
    fun displayName(raw: String?): String {
        val last = raw.orEmpty().replace('\\', '/').substringAfterLast('/')
        val clean = last.filter { !it.isISOControl() && it != '‮' && it != '‭' }.trim().trim('.')
        val name = clean.ifBlank { "공유된 오디오" }
        return if (name.length <= MAX_NAME) name else name.take(MAX_NAME - 1) + "…"
    }

    /** Extension for the UUID file name: from the (sanitised) name if it is a known audio one, else from MIME. */
    fun extension(name: String?, mime: String?): String {
        val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext in AUDIO_EXTENSIONS) return ext
        return MIME_EXT[mime?.lowercase()?.substringBefore(';')?.trim()] ?: "m4a"
    }

    /** Storage name: a random UUID. Nothing the sender controls ends up in the path. */
    fun storedName(uuid: String, ext: String): String {
        require(uuid.matches(Regex("[0-9a-fA-F-]{8,64}"))) { "bad uuid" }
        require(ext in AUDIO_EXTENSIONS) { "bad ext" }
        return "$uuid.$ext"
    }

    class CopyFailed(val reason: Reject) : Exception(reason.ko)

    data class Copied(val bytes: Long, val sha256: String)

    /**
     * Streams [input] to [output] while hashing. The size limit and free space are enforced *during* the copy:
     * a provider's SIZE column is not trusted. Throws [CopyFailed]; the caller deletes the partial file.
     */
    fun copy(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_BYTES,
        freeBytes: () -> Long = { Long.MAX_VALUE },
        minFree: Long = MIN_FREE_BYTES,
    ): Copied {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        var sinceCheck = 0L
        if (freeBytes() < minFree) throw CopyFailed(Reject.NO_SPACE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw CopyFailed(Reject.TOO_LARGE)
            sinceCheck += n
            if (sinceCheck >= 8L * 1024 * 1024) {
                sinceCheck = 0
                if (freeBytes() < minFree) throw CopyFailed(Reject.NO_SPACE)
            }
            md.update(buf, 0, n)
            output.write(buf, 0, n)
        }
        output.flush()
        return Copied(total, md.digest().joinToString("") { "%02x".format(it) })
    }

    /** Files in `imports/` no recording points at (and old enough not to be a share in progress). */
    fun orphans(files: List<Pair<String, Long>>, referencedNames: Set<String>, nowMs: Long): List<String> =
        files.filter { (name, modified) -> name !in referencedNames && nowMs - modified > ORPHAN_AGE_MS }.map { it.first }

    /** The file name of an `imports/` copy referenced by a recording's mediaUri, or null if it is not one. */
    fun importedName(mediaUri: String): String? {
        if (!mediaUri.startsWith("file:")) return null
        val path = mediaUri.substringAfter("file:").trimStart('/')
        val parts = path.split('/')
        if (parts.size < 2 || parts[parts.size - 2] != DIR) return null
        return parts.last().takeIf { it.isNotBlank() }
    }
}

/** One file on the confirmation sheet (I6: shown with length and cost before anything is transcribed). */
data class ImportItem(
    /** content:// of the picker (referenced, persistable) or file:// of our private copy (shared). */
    val uri: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val sha256: String?,
    val isCopy: Boolean,
    /** An existing recording with the same URI/SHA (live or deleted). */
    val existingId: Long? = null,
    val existingDeleted: Boolean = false,
    // ---- v3.1 device index (all optional: share/picker callers are unchanged)
    /** MediaStore folder: call detection by path, stored on the row. */
    val relativePath: String? = null,
    val volume: String? = null,
    /** The file's real DATE_ADDED (else the import time is used, as before). */
    val dateAddedSec: Long? = null,
    /** Recording time from the file name. */
    val recordedAtMs: Long? = null,
    /**
     * Tombstones: null = legacy rule ("전사 시작" revives every deleted match); false = never revive this one;
     * true = the user ticked it on the confirmation sheet (index path, §2.7).
     */
    val reviveApproved: Boolean? = null,
)

data class ImportBatch(val items: List<ImportItem>, val rejected: List<Pair<String, ImportRules.Reject>>) {
    val newItems get() = items.filter { it.existingId == null }
    val totalMs get() = items.filter { it.existingId == null || it.existingDeleted }.sumOf { it.durationMs }
}
