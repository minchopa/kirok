package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.SttArchive
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SttArchiveTest {
    private data class Entry(val name: String, val data: ByteArray = ByteArray(0), val type: Char = '0', val linkName: String = "")

    private fun archive(entries: List<Entry>): Pair<File, File> {
        val dir = Files.createTempDirectory("stt-archive").toFile()
        val file = File(dir, "model.tar.bz2")
        val tar = java.io.ByteArrayOutputStream()
        for (e in entries) {
            val header = ByteArray(512)
            fun put(offset: Int, text: String) {
                val b = text.toByteArray(Charsets.US_ASCII)
                System.arraycopy(b, 0, header, offset, minOf(b.size, 100))
            }
            put(0, e.name)
            put(100, "000644 \u0000")
            put(108, "000000 \u0000")
            put(116, "000000 \u0000")
            put(124, java.lang.Long.toOctalString(e.data.size.toLong()).padStart(11, '0') + " ")
            put(136, "00000000000 ")
            header[148] = ' '.code.toByte()
            repeat(8) { header[148 + it] = ' '.code.toByte() }
            header[156] = e.type.code.toByte()
            put(157, e.linkName)
            put(257, "ustar")
            put(263, "00")
            var sum = 0
            for (b in header) sum += b.toInt() and 0xff
            put(148, sum.toString(8).padStart(6, '0') + "\u0000 ")
            tar.write(header)
            if (e.data.isNotEmpty()) {
                tar.write(e.data)
                val pad = (512 - e.data.size % 512) % 512
                tar.write(ByteArray(pad))
            }
        }
        tar.write(ByteArray(1024))
        val raw = tar.toByteArray()
        BZip2CompressorOutputStream(file.outputStream().buffered()).use { it.write(raw) }
        return file to dir
    }

    private fun extract(archive: File, wanted: Set<String>, maxBytes: Long = 1024 * 1024): File {
        val dest = File(archive.parentFile, "out-${System.nanoTime()}")
        SttArchive.extract(archive, dest, wanted, maxBytes)
        return dest
    }

    @Test
    fun extractsWantedFilesOnly() {
        val (file, dir) = archive(listOf(
            Entry("pkg/", type = '5'),
            Entry("pkg/model.onnx", ByteArray(100) { 7 }),
            Entry("pkg/tokens.txt", ByteArray(20) { 3 }),
            Entry("pkg/extra.bin", ByteArray(500) { 1 }),
        ))
        val out = extract(file, setOf("model.onnx", "tokens.txt"))
        assertTrue(File(out, "model.onnx").isFile)
        assertTrue(File(out, "tokens.txt").isFile)
        assertFalse(File(out, "extra.bin").exists())
        dir.deleteRecursively()
    }

    @Test
    fun rejectsPathTraversalAbsoluteAndLinks() {
        val bad = listOf(
            listOf(Entry("../evil", byteArrayOf(1)), Entry("pkg/model.onnx", byteArrayOf(2))),
            listOf(Entry("/etc/evil", byteArrayOf(1)), Entry("pkg/model.onnx", byteArrayOf(2))),
            listOf(Entry("pkg/../evil", byteArrayOf(1)), Entry("pkg/model.onnx", byteArrayOf(2))),
            listOf(Entry("C:/evil", byteArrayOf(1)), Entry("pkg/model.onnx", byteArrayOf(2))),
            listOf(Entry("pkg/link", type = '2', linkName = "/etc/passwd"), Entry("pkg/model.onnx", byteArrayOf(2))),
            listOf(Entry("pkg/hard", type = '1', linkName = "pkg/model.onnx"), Entry("pkg/model.onnx", byteArrayOf(2))),
        )
        for (entries in bad) {
            val (file, dir) = archive(entries)
            try {
                SttArchive.extract(file, File(dir, "out"), setOf("model.onnx"), 1024 * 1024)
                fail("archive should be rejected: ${entries.first().name} type=${entries.first().type}")
            } catch (_: SttArchive.ArchiveException) {
            }
            assertFalse(File(dir.parentFile, "evil").exists())
            dir.deleteRecursively()
        }
    }

    @Test
    fun enforcesSizeCapDuplicatesAndMissingWantedFiles() {
        run {
            val (file, dir) = archive(listOf(Entry("pkg/model.onnx", ByteArray(2000))))
            try {
                SttArchive.extract(file, File(dir, "out"), setOf("model.onnx"), maxBytes = 1000)
                fail("size cap should fail")
            } catch (_: SttArchive.ArchiveException) {
            }
            dir.deleteRecursively()
        }
        run {
            val (file, dir) = archive(listOf(Entry("a/model.onnx", ByteArray(10)), Entry("b/model.onnx", ByteArray(10))))
            try {
                SttArchive.extract(file, File(dir, "out"), setOf("model.onnx"), 1_000_000)
                fail("duplicate basename should fail")
            } catch (_: SttArchive.ArchiveException) {
            }
            dir.deleteRecursively()
        }
        run {
            val (file, dir) = archive(listOf(Entry("pkg/model.onnx", ByteArray(10))))
            try {
                SttArchive.extract(file, File(dir, "out"), setOf("model.onnx", "tokens.txt"), 1_000_000)
                fail("missing wanted file should fail")
            } catch (_: SttArchive.ArchiveException) {
            }
            dir.deleteRecursively()
        }
        run {
            val (file, dir) = archive(listOf(Entry("../evil", ByteArray(10)), Entry("pkg/model.onnx", ByteArray(10))))
            try {
                SttArchive.extract(file, File(dir, "out"), setOf("model.onnx"), 1_000_000)
                fail("traversal entry must reject the archive even when not wanted")
            } catch (_: SttArchive.ArchiveException) {
            }
            dir.deleteRecursively()
        }
    }
}
