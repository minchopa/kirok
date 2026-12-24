package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.util.Hashing
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Moves a model file to its new home instead of downloading it again. */
object ModelFileMover {
    /**
     * Afterwards [target] is a verified copy, or nothing was lost. The move is one rename on the same volume, so a
     * process that dies leaves the file at exactly one of the two places. [old] is deleted only next to a verified
     * [target]; an [old] that does not verify is left alone until then. True: [target] is verified.
     */
    fun adopt(old: File, target: File, sizeBytes: Long, sha256: String): Boolean {
        if (!old.isFile) return false
        if (verified(target, sizeBytes, sha256)) {
            old.delete()
            return true
        }
        if (!verified(old, sizeBytes, sha256)) return false
        target.parentFile?.mkdirs()
        return runCatching { Files.move(old.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }.isSuccess
    }

    private fun verified(f: File, sizeBytes: Long, sha256: String): Boolean =
        f.isFile && f.length() == sizeBytes && runCatching { f.inputStream().use(Hashing::sha256Hex) }.getOrNull().equals(sha256, ignoreCase = true)
}
