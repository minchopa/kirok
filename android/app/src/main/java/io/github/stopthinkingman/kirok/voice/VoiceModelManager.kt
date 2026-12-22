package io.github.stopthinkingman.kirok.voice

import android.content.Context
import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class VoiceModelException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * On-demand model download (VOICE_FINGERPRINT_PLAN §0.3, §2): models are never bundled in the APK, downloaded once
 * to `filesDir/models/<fileName>`, verified against the pinned SHA-256 and size, then atomically renamed.
 * Respects the global Wi-Fi-only setting through [NetworkGate]; cancellation removes the `.part` file.
 */
class VoiceModelManager(
    private val context: Context,
    private val http: OkHttpClient,
    private val wifiOnly: suspend () -> Boolean,
) {
    val modelsDir: File get() = File(context.filesDir, "models").apply { mkdirs() }

    /** Stored as `filesDir/models/<modelId>.onnx` (plan §2); [VoiceModelSpec.fileName] is only the source name. */
    fun modelFile(spec: VoiceModelSpec): File = File(modelsDir, "${spec.id}.onnx")

    fun modelFile(modelId: String): File? = VoiceModels.byId(modelId)?.let(::modelFile)

    fun isReady(spec: VoiceModelSpec): Boolean {
        val f = modelFile(spec)
        return f.isFile && f.length() == spec.sizeBytes
    }

    fun isReady(modelId: String): Boolean = VoiceModels.byId(modelId)?.let(::isReady) ?: false

    fun sha256(file: File): String = file.inputStream().use { Hashing.sha256Hex(it) }

    suspend fun download(
        spec: VoiceModelSpec,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val dest = modelFile(spec)
        if (isReady(spec)) return@withContext dest
        if (!io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowedNow(wifiOnly) { NetworkGate.route(context) }) {
            throw VoiceModelException("Wi‑Fi에 연결되면 음성 모델을 내려받습니다")
        }
        val tmp = File(modelsDir, spec.fileName + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        val request = Request.Builder().url(spec.url).get().build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw VoiceModelException("모델 다운로드 실패 (HTTP ${response.code})")
                val body = response.body ?: throw VoiceModelException("모델 응답이 비어 있습니다")
                val total = body.contentLength().takeIf { it > 0 } ?: spec.sizeBytes
                body.byteStream().use { input ->
                    tmp.outputStream().buffered().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                            output.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (sha != spec.sha256) throw VoiceModelException("모델 무결성 검사(SHA-256)에 실패했습니다")
            if (tmp.length() != spec.sizeBytes) throw VoiceModelException("모델 파일 크기가 예상과 다릅니다")
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: VoiceModelException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw VoiceModelException("모델을 내려받지 못했습니다: ${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }
}
