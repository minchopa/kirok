package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.SttDownloadException
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttDownloadPhase
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttDownloader
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class SttDownloaderTest {
    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun tempBase(): File = java.nio.file.Files.createTempDirectory("stt-dl").toFile()

    private fun bz2Tar(files: Map<String, ByteArray>): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        BZip2CompressorOutputStream(bytes).use { bz -> TarArchiveOutputStream(bz).use { tar ->
            for ((name, data) in files) {
                val e = TarArchiveEntry(name).apply { size = data.size.toLong(); mode = 0b110_100_100 }
                tar.putArchiveEntry(e); tar.write(data); tar.closeArchiveEntry()
            }
        } }
        return bytes.toByteArray()
    }

    @Test
    fun resumesWithRangeAndVerifiesSha() = runBlocking<Unit> {
        val content = ByteArray(100_000) { (it * 7 + 3).toByte() }
        val base = tempBase()
        base.mkdirs()
        val id = "test-model"
        File(base, "$id.part").writeBytes(content.copyOfRange(0, 40_000))
        MockWebServer().use { server ->
            val remaining = content.copyOfRange(40_000, content.size)
            server.enqueue(
                MockResponse().setResponseCode(206)
                    .addHeader("Content-Range", "bytes 40000-99999/100000")
                    .setBody(Buffer().write(remaining)),
            )
            server.start()
            val phases = mutableListOf<SttDownloadPhase>()
            val dir = SttDownloader(base, OkHttpClient()).install(
                id = id, url = server.url("/model.onnx").toString(), sha256 = sha(content),
                downloadBytes = content.size.toLong(), installedBytes = content.size.toLong(),
                files = mapOf("model" to "model.onnx"),
                onProgress = { done, total -> assertEquals(content.size.toLong(), total.coerceAtLeast(done)) },
                onPhase = { phases += it },
            )
            val req: RecordedRequest = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("bytes=40000-", req.getHeader("Range"))
            assertArrayEquals(content, File(dir, "model.onnx").readBytes())
            assertFalse(File(base, "$id.part").exists())
            assertTrue(SttDownloader(base, OkHttpClient()).isReady(id, listOf("model.onnx")))
            assertTrue(SttDownloadPhase.VERIFYING in phases)
        }
        base.deleteRecursively()
    }

    private fun gz(bytes: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(bytes) } }.toByteArray()

    /** Installs [body] as a gzipped model that should unpack to [installed] bytes. */
    private suspend fun installGz(base: File, body: ByteArray, installed: Long): File = MockWebServer().use { server ->
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(body)))
        server.start()
        SttDownloader(base, OkHttpClient()).install(
            id = "tiny", url = server.url("/ko.tzf.gz").toString(), sha256 = sha(body), downloadBytes = body.size.toLong(),
            installedBytes = installed, files = mapOf("model" to "ko.tzf"),
        )
    }

    @Test
    fun gzippedModelIsUnpackedAndADamagedOneIsInstalledAgain() = runBlocking<Unit> {
        val content = ByteArray(200_000) { (it * 7 + 3).toByte() }
        val size = content.size.toLong()
        val base = tempBase()
        val file = File(installGz(base, gz(content), size), "ko.tzf")
        assertArrayEquals(content, file.readBytes())
        assertEquals(listOf("tiny"), base.list()!!.toList())
        file.writeBytes(content.copyOf(1_000))
        assertFalse(SttDownloader(base, OkHttpClient()).isReady("tiny", listOf("ko.tzf"), size))
        installGz(base, gz(content), size)
        assertArrayEquals(content, file.readBytes())
        base.deleteRecursively()
    }

    @Test
    fun gzippedModelOfAnotherSizeOrCutShortIsRefused() = runBlocking<Unit> {
        val content = ByteArray(200_000) { (it * 7 + 3).toByte() }
        val size = content.size.toLong()
        for ((body, want) in listOf(gz(content) to size - 1, gz(content) to size + 1, gz(content).let { it.copyOf(it.size / 2) } to size, content to size)) {
            val base = tempBase()
            try {
                installGz(base, body, want)
                fail("should be refused")
            } catch (_: SttDownloadException) {
            }
            assertEquals(emptyList<String>(), base.list()!!.toList())
            base.deleteRecursively()
        }
    }

    @Test
    fun shaMismatchDeletesPartAndFails() = runBlocking<Unit> {
        val content = ByteArray(10_000) { 1 }
        val base = tempBase()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(content)))
            server.start()
            try {
                SttDownloader(base, OkHttpClient()).install(
                    id = "bad", url = server.url("/model.onnx").toString(), sha256 = "0".repeat(64),
                    downloadBytes = content.size.toLong(), installedBytes = content.size.toLong(),
                    files = mapOf("model" to "model.onnx"),
                )
                fail("sha mismatch should fail")
            } catch (e: SttDownloadException) {
                assertTrue(e.message!!.contains("SHA-256"))
            }
            assertFalse(File(base, "bad.part").exists())
            assertFalse(File(base, "bad").exists())
        }
        base.deleteRecursively()
    }

    @Test
    fun cancelDeletesPartialDownload() = runBlocking<Unit> {
        val content = ByteArray(512 * 1024) { (it % 251).toByte() }
        val base = tempBase()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(content)))
            server.start()
            var cancelled = false
            try {
                SttDownloader(base, OkHttpClient()).install(
                    id = "cancel", url = server.url("/model.onnx").toString(), sha256 = sha(content),
                    downloadBytes = content.size.toLong(), installedBytes = content.size.toLong(),
                    files = mapOf("model" to "model.onnx"),
                    onProgress = { done, _ -> if (done >= 64 * 1024) throw CancellationException("user cancel") },
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("expected cancellation", cancelled)
            assertFalse(File(base, "cancel.part").exists())
            assertFalse(File(base, "cancel").exists())
        }
        base.deleteRecursively()
    }

    @Test
    fun installsVerifiedTarArchiveAndRejectsTraversalArchive() = runBlocking<Unit> {
        val tar = bz2Tar(mapOf("pkg/model.onnx" to "hello".toByteArray(), "pkg/tokens.txt" to "tok".toByteArray()))
        val base = tempBase()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tar)))
            server.start()
            val dir = SttDownloader(base, OkHttpClient()).install(
                id = "tar-model", url = server.url("/model.tar.bz2").toString(), sha256 = sha(tar),
                downloadBytes = tar.size.toLong(), installedBytes = 8,
                files = mapOf("model" to "model.onnx", "tokens" to "tokens.txt"),
            )
            assertEquals("hello", File(dir, "model.onnx").readText())
            assertEquals("tok", File(dir, "tokens.txt").readText())
        }
        val evil = bz2Tar(mapOf("../evil" to "x".toByteArray(), "pkg/model.onnx" to "hello".toByteArray()))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(evil)))
            server.start()
            try {
                SttDownloader(base, OkHttpClient()).install(
                    id = "evil-model", url = server.url("/evil.tar.bz2").toString(), sha256 = sha(evil),
                    downloadBytes = evil.size.toLong(), installedBytes = 5,
                    files = mapOf("model" to "model.onnx"),
                )
                fail("traversal archive must fail")
            } catch (e: SttDownloadException) {
                assertTrue(e.message!!.contains("압축"))
            }
            assertFalse(File(base, "evil-model").exists())
            assertFalse(File(base, "evil").exists())
        }
        base.deleteRecursively()
    }

    /** The first two models of a new installation are fetched at once: the folder appears between the look and the making. */
    @Test
    fun theFolderMadeByAnotherDownloadIsFine() = runBlocking<Unit> {
        val path = File(tempBase(), "models").path
        val racing = object : File(path) {
            override fun exists() = false
            override fun mkdirs(): Boolean { File(path).mkdirs(); return false }
        }
        val model = "model".toByteArray()
        assertTrue(File(installGz(racing, gz(model), model.size.toLong()), "ko.tzf").isFile)
        // A file in its place is still an error.
        val file = File(tempBase(), "models").apply { writeText("x") }
        try { installGz(file, gz(model), model.size.toLong()); fail() } catch (e: SttDownloadException) { assertTrue(e.message!!.contains("모델 폴더")) }
    }

    @Test
    fun diskSpaceRuleKeepsMargin() {
        val specs = listOf(100L to 50L, 200L to 100L)
        assertTrue(SttModelManager.hasEnoughSpace(SttModelManager.DISK_MARGIN_BYTES + 450L, specs))
        assertFalse(SttModelManager.hasEnoughSpace(SttModelManager.DISK_MARGIN_BYTES + 449L, specs))
    }

    @Test
    fun freeBytesOfMissingModelFolderUsesTheVolume() {
        // Fresh install: filesDir/stt-models does not exist yet, and File.usableSpace of a missing path is 0.
        val root = kotlin.io.path.createTempDirectory("stt-free").toFile()
        try {
            val missing = java.io.File(root, "stt-models/sense-voice")
            assertEquals(0L, missing.usableSpace)
            assertEquals(root.usableSpace, SttModelManager.freeBytes(missing))
            assertTrue(SttModelManager.freeBytes(missing) > 0)
        } finally {
            root.deleteRecursively()
        }
    }
}
