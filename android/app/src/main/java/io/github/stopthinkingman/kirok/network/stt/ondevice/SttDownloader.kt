package io.github.stopthinkingman.kirok.network.stt.ondevice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import io.github.stopthinkingman.kirok.util.await
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

open class SttDownloadException(message: String) : IOException(message)

/** All bytes came, and they are not the ones this app was built for. */
class SttHashException : SttDownloadException("모델 무결성 검사(SHA-256)에 실패했습니다")

enum class SttDownloadPhase { DOWNLOADING, VERIFYING, EXTRACTING }

/**
 * Resumable, SHA-256-pinned model downloader and installer (JVM-testable; Android wrapper is [SttModelManager]).
 * Partial downloads stay as `<id>.part` and continue with an HTTP Range request; cancellation deletes the part.
 */
class SttDownloader(private val baseDir: File, private val http: OkHttpClient) {

    /** [exactBytes]: the size a single-file model must have, so that a damaged one is installed again. */
    fun isReady(id: String, requiredFiles: List<String>, exactBytes: Long? = null): Boolean {
        if (requiredFiles.isEmpty()) return false
        val dir = File(baseDir, id)
        return dir.isDirectory && requiredFiles.all { name ->
            val f = File(dir, name)
            name.isSafeFileName() && f.isFile && f.length() > 0L && (exactBytes == null || f.length() == exactBytes)
        }
    }

    suspend fun install(
        id: String,
        url: String,
        sha256: String,
        downloadBytes: Long,
        installedBytes: Long,
        files: Map<String, String>,
        notices: List<String> = emptyList(),
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        onPhase: (SttDownloadPhase) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        require(id.isSafeFileName()) { "invalid model id" }
        val required = (files.values + notices)
        require(required.isNotEmpty() && required.all { it.isSafeFileName() }) { "invalid model file list" }
        val finalDir = File(baseDir, id)
        val exact = SttArchive.exactBytes(url, downloadBytes, installedBytes)
        if (isReady(id, required, exact)) return@withContext finalDir
        // False also when another download has just made it.
        if (!baseDir.mkdirs() && !baseDir.isDirectory) throw SttDownloadException("모델 폴더를 만들 수 없습니다")
        val part = File(baseDir, "$id.part")
        onPhase(SttDownloadPhase.DOWNLOADING)
        var attempt = 0
        while (true) {
            attempt++
            try {
                downloadToPart(url, sha256, downloadBytes, part, onProgress)
                break
            } catch (e: RangeRejected) {
                part.delete()
                if (attempt >= 2) throw SttDownloadException("모델을 이어받지 못했습니다. 다시 시도해 주세요.")
            }
        }
        onPhase(SttDownloadPhase.VERIFYING)
        if (part.length() != downloadBytes) {
            part.delete()
            throw SttDownloadException("모델 파일 크기가 예상과 다릅니다 (${part.length()} / $downloadBytes)")
        }
        val digest = sha256Hex(part)
        if (!digest.equals(sha256, ignoreCase = true)) {
            part.delete()
            throw SttHashException()
        }
        val staging = File(baseDir, "$id.tmp")
        try {
            staging.deleteRecursively()
            if (!staging.mkdirs()) throw SttDownloadException("모델을 풀 폴더를 만들 수 없습니다")
            if (SttArchive.isTar(url)) {
                onPhase(SttDownloadPhase.EXTRACTING)
                SttArchive.extract(part, staging, required.toSet(), maxBytes = installedBytes)
            } else {
                val name = files.values.singleOrNull()
                    ?: throw SttDownloadException("단일 파일 모델에 파일 이름이 하나가 아닙니다")
                if (SttArchive.isGzip(url)) {
                    onPhase(SttDownloadPhase.EXTRACTING)
                    SttArchive.gunzip(part, File(staging, name), installedBytes)
                } else if (!part.renameTo(File(staging, name))) {
                    part.copyTo(File(staging, name), overwrite = true)
                }
            }
            if (!isReadyIn(staging, required)) throw SttDownloadException("설치한 모델 파일이 올바르지 않습니다")
            part.delete()
            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!staging.renameTo(finalDir)) {
                staging.copyRecursively(finalDir, overwrite = true)
                staging.deleteRecursively()
            }
            if (!isReady(id, required)) throw SttDownloadException("모델 설치를 마치지 못했습니다")
            finalDir
        } catch (e: CancellationException) {
            part.delete()
            staging.deleteRecursively()
            throw e
        } catch (e: SttArchive.ArchiveException) {
            part.delete()
            staging.deleteRecursively()
            throw SttDownloadException("모델 압축을 안전하게 풀지 못했습니다 (${e.message})")
        } catch (e: SttDownloadException) {
            part.delete()
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            part.delete()
            staging.deleteRecursively()
            throw e
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private class RangeRejected : Exception()

    private suspend fun downloadToPart(
        url: String,
        sha256: String,
        downloadBytes: Long,
        part: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var existing = if (part.isFile) part.length() else 0L
        if (existing > downloadBytes) {
            part.delete()
            existing = 0L
        }
        val builder = Request.Builder().url(url).get()
        if (existing > 0) builder.header("Range", "bytes=$existing-")
        val call = http.newCall(builder.build())
        val watcher = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch {
            try { kotlinx.coroutines.awaitCancellation() } finally { runCatching { call.cancel() } }
        }
        try {
            val response = call.await()
            response.use { res ->
                when {
                    res.code == 416 && existing > 0 -> throw RangeRejected()
                    res.code == 206 -> {
                        val contentRange = res.header("Content-Range").orEmpty()
                        val start = Regex("bytes\\s+(\\d+)-").find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                        if (start != null && start != existing) throw RangeRejected()
                        if (res.code == 206 && start == null) throw RangeRejected()
                    }
                    res.code == 200 -> {
                        if (existing > 0) {
                            part.delete()
                            existing = 0L
                        }
                    }
                    else -> throw SttDownloadException("모델 다운로드 실패 (HTTP ${res.code})")
                }
                val body = res.body ?: throw SttDownloadException("모델 응답이 비어 있습니다")
                val total = if (downloadBytes > 0) downloadBytes else existing + body.contentLength()
                onProgress(existing, total)
                var done = existing
                body.byteStream().use { input ->
                    (if (existing > 0) part.appendBytes() else part.outputStream()).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            if (done + n > downloadBytes) throw SttDownloadException("모델 파일이 예상보다 큽니다")
                            output.write(buffer, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                        output.flush()
                    }
                }
                if (done < total) throw IOException("incomplete body: $done / $total")
            }
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: SttDownloadException) {
            throw e
        } catch (e: RangeRejected) {
            throw e
        } catch (e: IOException) {
            if (!coroutineContext.isActive) {
                part.delete()
                throw CancellationException("cancelled")
            }
            throw e
        } finally {
            watcher.cancel()
        }
    }

    private fun File.appendBytes() = java.io.FileOutputStream(this, true)

    private fun isReadyIn(dir: File, required: List<String>): Boolean =
        required.all { name -> val f = File(dir, name); f.isFile && f.length() > 0L }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

internal fun String.isSafeFileName(): Boolean =
    isNotEmpty() && length <= 128 && this != "." && this != ".." && all { it.isLetterOrDigit() || it in "._-" } && first().isLetterOrDigit()

/** Delete a partially installed model directory and its temp files. */
fun deleteModelFiles(baseDir: File, id: String) {
    if (!id.isSafeFileName()) return
    File(baseDir, id).deleteRecursively()
    File(baseDir, "$id.part").delete()
    File(baseDir, "$id.tmp").deleteRecursively()
}
