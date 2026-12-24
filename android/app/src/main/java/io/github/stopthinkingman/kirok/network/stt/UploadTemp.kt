package io.github.stopthinkingman.kirok.network.stt

import java.io.File
import java.util.UUID

/**
 * The copies made to convert and send a recording, in a folder of their own (`cacheDir/stt-upload`). Whoever makes one
 * deletes it; a process that is killed cannot, so the next one does ([sweep]).
 *
 * Every name starts with an id of this process. That tells a leftover from the file of a transcription that
 * WorkManager started again before the sweep came round: nothing written by the living process is ever a leftover.
 */
internal class UploadTemp(private val cache: File, private val process: String = PROCESS) {
    private val dir get() = File(cache, DIR)
    val usableSpace: Long get() = cache.usableSpace

    fun create(suffix: String): File {
        dir.mkdirs()
        return File.createTempFile("$process-", suffix, dir)
    }

    /** Returns how many were deleted. Touches this folder, and in the cache folder only names that v0.10.1 and before gave. */
    fun sweep(): Int {
        val left = dir.listFiles { f -> f.isFile && !f.name.startsWith("$process-") }?.toList().orEmpty() +
            cache.listFiles { f -> f.isFile && OLD.matches(f.name) }?.toList().orEmpty()
        return left.count { it.delete() }
    }

    companion object {
        const val DIR = "stt-upload"
        private val PROCESS = UUID.randomUUID().toString().take(8)
        /** `File.createTempFile("stt", …)` right in the cache folder. */
        private val OLD = Regex("stt-?\\d+\\.(ogg|audio)")
    }
}
