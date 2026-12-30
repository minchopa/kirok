package io.github.stopthinkingman.kirok.network.stt.ondevice

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.util.zip.GZIPInputStream

/** Safe extraction of model archives (tar.bz2, or one gzipped file): no absolute paths, `..`, links or unbounded output. */
object SttArchive {
    class ArchiveException(message: String) : Exception(message)

    private const val MAX_ENTRIES = 10_000

    fun isTar(url: String): Boolean = url.endsWith(".tar.bz2", ignoreCase = true)
    fun isGzip(url: String): Boolean = url.endsWith(".gz", ignoreCase = true)

    /** The size of the one installed file, or null when the download is an archive of several. */
    fun exactBytes(url: String, downloadBytes: Long, installedBytes: Long): Long? =
        if (isTar(url)) null else if (isGzip(url)) installedBytes else downloadBytes

    /** Unpacks a gzipped file; the result must be [bytes] long. */
    fun gunzip(archive: File, out: File, bytes: Long) {
        var total = 0L
        try {
            GZIPInputStream(archive.inputStream().buffered()).use { input ->
                out.outputStream().buffered().use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > bytes) throw ArchiveException("extracted size exceeds limit")
                        stream.write(buffer, 0, n)
                    }
                }
            }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: Exception) {
            throw ArchiveException("invalid archive: ${e.javaClass.simpleName}")
        }
        if (total != bytes) throw ArchiveException("extracted size is $total, not $bytes")
    }

    fun extract(archive: File, destDir: File, wanted: Set<String>, maxBytes: Long) {
        require(wanted.isNotEmpty()) { "no wanted files" }
        require(wanted.all { it.isNotBlank() && '/' !in it && '\\' !in it && it != "." && it != ".." }) { "bad wanted file" }
        if (maxBytes <= 0) throw ArchiveException("extracted size cap missing")
        if (!destDir.exists() && !destDir.mkdirs()) throw ArchiveException("cannot create model folder")
        val destCanonical = destDir.canonicalFile
        val found = HashSet<String>()
        var total = 0L
        var entries = 0
        try {
            BZip2CompressorInputStream(BufferedInputStream(archive.inputStream()), true).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        if (++entries > MAX_ENTRIES) throw ArchiveException("too many archive entries")
                        val rawName = entry.name
                        if (rawName.isEmpty() || rawName.indexOf('\u0000') >= 0) throw ArchiveException("invalid entry name")
                        if (rawName.startsWith("/") || rawName.startsWith("\\") || Regex("^[A-Za-z]:").containsMatchIn(rawName)) {
                            throw ArchiveException("absolute entry path")
                        }
                        val segments = rawName.split('/', '\\')
                        if (segments.any { it == ".." }) throw ArchiveException("entry path traversal")
                        if (entry.isSymbolicLink || entry.isLink || entry.linkName.orEmpty().isNotEmpty()) {
                            throw ArchiveException("link entries are not allowed")
                        }
                        if (entry.isDirectory) continue
                        if (!entry.isFile) throw ArchiveException("unsupported archive entry type")
                        val base = segments.lastOrNull { it.isNotEmpty() && it != "." } ?: continue
                        if (base !in wanted) continue
                        if (!found.add(base)) throw ArchiveException("duplicate entry: $base")
                        val out = File(destDir, base)
                        if (out.canonicalFile.parentFile != destCanonical) throw ArchiveException("destination escape")
                        val buffer = ByteArray(64 * 1024)
                        out.outputStream().buffered().use { stream ->
                            while (true) {
                                val n = tar.read(buffer)
                                if (n < 0) break
                                if (n == 0) continue
                                total += n
                                if (total > maxBytes) throw ArchiveException("extracted size exceeds limit")
                                stream.write(buffer, 0, n)
                            }
                        }
                        if (out.length() == 0L) throw ArchiveException("empty model file: $base")
                    }
                }
            }
        } catch (e: ArchiveException) {
            throw e
        } catch (e: Exception) {
            throw ArchiveException("invalid archive: ${e.javaClass.simpleName}")
        }
        val missing = wanted - found
        if (missing.isNotEmpty()) throw ArchiveException("archive missing files: ${missing.joinToString(",")}")
    }
}
