package io.github.stopthinkingman.kirok.network.stt.ondevice

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 16 kHz mono int16 little-endian PCM of one on-device job (`cacheDir/stt-pcm/<jobId>.pcm`), written during the
 * transcription pass so diarization never decodes the recording a second time. The file is written as
 * `<jobId>.pcm.part` and renamed when the pass ends: only a renamed file is complete.
 */
class PcmSpool(private val dir: File) {
    private val jobIdRegex = Regex("^([a-f0-9-]{8,64}|$POST[0-9]{1,19})$", RegexOption.IGNORE_CASE)

    fun file(jobId: String): File {
        require(jobIdRegex.matches(jobId)) { "invalid job id" }
        return File(dir, "$jobId.pcm")
    }

    private fun part(jobId: String): File = File(dir, "${file(jobId).name}.part")

    fun isComplete(jobId: String): Boolean = file(jobId).let { it.isFile && it.length() > 0 && it.length() % 2 == 0L }

    /** Bytes free for the spool (cache partition). */
    fun usableSpace(): Long = (if (dir.exists()) dir else dir.parentFile ?: dir).usableSpace

    fun open(jobId: String): Writer {
        if (!dir.exists() && !dir.mkdirs()) error("cannot create stt-pcm folder")
        file(jobId).delete()
        return Writer(part(jobId), file(jobId))
    }

    fun delete(jobId: String) {
        if (!jobIdRegex.matches(jobId)) return
        file(jobId).delete()
        part(jobId).delete()
    }

    /**
     * Removes spools of other jobs that are gone ([hasJob] false) and unfinished `.part` files of other jobs
     * (only one on-device job runs at a time). A finished spool of a job waiting for charging is kept.
     */
    fun sweepExcept(jobId: String, hasJob: (String) -> Boolean = { false }) {
        dir.listFiles()?.forEach { f ->
            val id = f.name.substringBefore('.')
            // Written by the separation of a stored transcript, which clears its own ([sweepPost]).
            if (id == jobId || id.startsWith(POST)) return@forEach
            if (f.name.endsWith(".pcm") && jobIdRegex.matches(id) && hasJob(id)) return@forEach
            f.delete()
        }
    }

    /** Removes what separations of a killed process left; [running]: the recording is being worked on right now. */
    fun sweepPost(running: (Long) -> Boolean) {
        dir.listFiles { f -> f.name.startsWith(POST) }?.forEach { f ->
            val id = f.name.removePrefix(POST).substringBefore('.').toLongOrNull()
            if (id == null || !running(id)) f.delete()
        }
    }

    /** Number of samples in a complete spool. */
    fun samples(jobId: String): Long = file(jobId).length() / 2

    /** Reads a complete spool into [out] (exactly [samples] floats, scaled like the decoder: s / 32768). */
    fun readInto(jobId: String, out: FloatArray) {
        val buf = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        FileInputStream(file(jobId)).channel.use { ch ->
            while (pos < out.size) {
                buf.clear()
                if (ch.read(buf) < 0) break
                buf.flip()
                val shorts = buf.asShortBuffer()
                val n = minOf(shorts.remaining(), out.size - pos)
                for (i in 0 until n) out[pos + i] = shorts.get(i) / 32768f
                pos += n
                // An odd trailing byte stays for the next read.
                val used = n * 2
                if (used < buf.limit()) {
                    buf.position(used)
                    ch.position(ch.position() - buf.remaining())
                }
            }
        }
        check(pos == out.size) { "pcm spool shorter than expected ($pos < ${out.size})" }
    }

    class Writer internal constructor(private val part: File, private val target: File) : AutoCloseable {
        private val out = BufferedOutputStream(FileOutputStream(part), 64 * 1024)
        private val bytes = ByteArray(2 * 8_000)
        private var closed = false
        var samples: Long = 0
            private set

        /** Decoder floats are exact `s / 32768f` values, so this restores the original int16 samples. */
        fun write(chunk: FloatArray) {
            var i = 0
            while (i < chunk.size) {
                val n = minOf(chunk.size - i, bytes.size / 2)
                for (k in 0 until n) {
                    val s = Math.round(chunk[i + k] * 32768f).coerceIn(-32768, 32767)
                    bytes[2 * k] = s.toByte()
                    bytes[2 * k + 1] = (s shr 8).toByte()
                }
                out.write(bytes, 0, 2 * n)
                i += n
            }
            samples += chunk.size
        }

        /** Flushes and publishes the spool as complete. */
        fun finish() {
            close()
            target.delete()
            if (!part.renameTo(target)) error("cannot publish pcm spool")
        }

        override fun close() {
            if (closed) return
            closed = true
            out.close()
        }
    }

    companion object {
        private const val POST = "post-"
        /** Spool of the separation of recording [id]'s stored transcript. */
        fun postKey(id: Long) = "$POST$id"
    }
}
