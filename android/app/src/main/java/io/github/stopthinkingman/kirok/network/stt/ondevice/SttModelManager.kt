package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.util.NetworkGate
import io.github.stopthinkingman.kirok.worker.Notifications
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface ModelState {
    data object Absent : ModelState
    data object Queued : ModelState
    data class Downloading(val downloaded: Long, val total: Long) : ModelState
    data object Verifying : ModelState
    data object Extracting : ModelState
    data object WaitingWifi : ModelState
    data class Failed(val message: String) : ModelState
    data object Ready : ModelState
}

class SttModelInUseException(message: String) : Exception(message)

/** Download/enable manager for on-device transcription models (core downloader is [SttDownloader]). */
class SttModelManager(
    private val context: Context,
    http: OkHttpClient,
    val catalog: SttCatalog,
    private val wifiOnly: suspend () -> Boolean,
) {
    val baseDir: File get() = File(context.filesDir, "stt-models")
    private val downloader = SttDownloader(baseDir, http)
    private val locks = HashMap<String, Mutex>()
    private val inUse = HashMap<String, Int>()
    private val _states = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val states: StateFlow<Map<String, ModelState>> = _states

    private fun lockFor(id: String): Mutex = synchronized(locks) { locks.getOrPut(id) { Mutex() } }

    fun modelDir(id: String): File = File(baseDir, id)
    fun supportDir(id: String): File = File(baseDir, id)

    fun isSupportReady(id: String): Boolean {
        val spec = catalog.support(id) ?: return false
        return downloader.isReady(id, spec.requiredFiles)
    }

    fun isReady(id: String): Boolean {
        val spec = catalog.model(id) ?: return false
        return downloader.isReady(id, spec.requiredFiles) && spec.requires.all { isSupportReady(it) }
    }

    fun stateOf(id: String): ModelState = _states.value[id] ?: if (isReady(id)) ModelState.Ready else ModelState.Absent

    fun updateState(id: String, state: ModelState) {
        _states.value = _states.value.toMutableMap().also { it[id] = state }
    }

    /** Registers a running transcription on a model; deletion is refused while in use. */
    @Synchronized
    fun beginUse(id: String): Boolean {
        if (!isReady(id)) return false
        inUse[id] = (inUse[id] ?: 0) + 1
        return true
    }

    @Synchronized
    fun endUse(id: String) {
        val n = (inUse[id] ?: 0) - 1
        if (n <= 0) inUse.remove(id) else inUse[id] = n
    }

    /** Re-kick downloads that were waiting for Wi-Fi when the process is alive and a network comes up. */
    fun rekickWaiting() {
        val waiting = _states.value.filterValues { it == ModelState.WaitingWifi }.keys
        waiting.forEach { WorkScheduler.enqueueModelDownload(context, it) }
    }

    fun enqueueInstall(id: String) {
        if (catalog.model(id) == null) return
        if (isReady(id)) { updateState(id, ModelState.Ready); return }
        updateState(id, ModelState.Queued)
        WorkScheduler.enqueueModelDownload(context, id)
    }

    fun cancel(id: String) {
        WorkScheduler.cancelModelDownload(context, id)
        updateState(id, ModelState.Absent)
    }

    @Synchronized
    private fun inUseCount(id: String): Int = inUse[id] ?: 0

    fun delete(id: String): Boolean {
        if (catalog.model(id) == null && catalog.support(id) == null) return false
        if (inUseCount(id) > 0) throw SttModelInUseException("전사 중인 모델은 삭제할 수 없습니다")
        WorkScheduler.cancelModelDownload(context, id)
        deleteModelFiles(baseDir, id)
        updateState(id, ModelState.Absent)
        return true
    }

    internal suspend fun installNow(id: String) {
        val spec = catalog.model(id) ?: run {
            updateState(id, ModelState.Failed("알 수 없는 모델입니다"))
            return
        }
        if (isReady(id)) { updateState(id, ModelState.Ready); return }
        lockFor(id).withLock {
            if (isReady(id)) { updateState(id, ModelState.Ready); return@withLock }
            if (!io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowedNow(wifiOnly) { NetworkGate.route(context) }) {
                updateState(id, ModelState.WaitingWifi)
                throw WifiRequiredException()
            }
            val supports = catalog.requiredSupport(id)
            val spaceSpecs = supports.map { it.downloadBytes to it.installedBytes } + (spec.downloadBytes to spec.installedBytes)
            if (!hasEnoughSpace(freeBytes(baseDir), spaceSpecs)) {
                updateState(id, ModelState.Failed("저장 공간이 부족합니다. 기기 저장 공간을 비워 주세요"))
                throw SttInstallException("저장 공간이 부족합니다")
            }
            try {
                for (s in supports) {
                    if (!isSupportReady(s.id)) {
                        updateState(id, ModelState.Queued)
                        downloader.install(
                            id = s.id, url = s.url, sha256 = s.sha256, downloadBytes = s.downloadBytes,
                            installedBytes = s.installedBytes, files = s.files, notices = s.notices,
                            onProgress = { done, total -> updateState(id, ModelState.Downloading(done, total)) },
                            onPhase = { phase ->
                                if (phase == SttDownloadPhase.DOWNLOADING) updateState(id, ModelState.Downloading(0, s.downloadBytes))
                            },
                        )
                    }
                }
                updateState(id, ModelState.Queued)
                downloader.install(
                    id = spec.id, url = spec.url, sha256 = spec.sha256, downloadBytes = spec.downloadBytes,
                    installedBytes = spec.installedBytes, files = spec.files, notices = spec.notices,
                    onProgress = { done, total -> updateState(id, ModelState.Downloading(done, total)) },
                    onPhase = { phase ->
                        updateState(id, when (phase) {
                            SttDownloadPhase.DOWNLOADING -> ModelState.Downloading(0, spec.downloadBytes)
                            SttDownloadPhase.VERIFYING -> ModelState.Verifying
                            SttDownloadPhase.EXTRACTING -> ModelState.Extracting
                        })
                    },
                )
                updateState(id, ModelState.Ready)
            } catch (e: CancellationException) {
                // Explicit cancel (UI/WorkManager) removes any partial download.
                deleteModelFiles(baseDir, id)
                throw e
            } catch (e: WifiRequiredException) {
                throw e
            } catch (e: Exception) {
                updateState(id, ModelState.Failed(e.message ?: "모델을 설치하지 못했습니다"))
                throw e
            }
        }
    }

    class WifiRequiredException : Exception("Wi-Fi에 연결되면 모델을 내려받습니다")
    class SttInstallException(message: String) : Exception(message)

    companion object {
        const val DISK_MARGIN_BYTES = 128L * 1024 * 1024

        /**
         * Free bytes on the volume of [dir]. [File.getUsableSpace] is 0 for a path that does not exist, and
         * `stt-models` does not exist before the first model on a fresh install, so the nearest existing parent counts.
         */
        fun freeBytes(dir: File): Long {
            var d: File? = dir.absoluteFile
            while (d != null && !d.exists()) d = d.parentFile
            return d?.usableSpace ?: 0L
        }

        fun hasEnoughSpace(freeBytes: Long, specs: List<Pair<Long, Long>>): Boolean {
            var need = DISK_MARGIN_BYTES
            for ((download, installed) in specs) need += download + installed
            return freeBytes >= need
        }
    }
}

/** WorkManager entry point for installing one on-device model (supports and model, verified and safely extracted). */
class SttModelDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(WorkScheduler.KEY_MODEL_ID) ?: return Result.failure()
        val g = applicationContext.graph
        return try {
            try {
                setForeground(foregroundInfo(id))
            } catch (_: Exception) {
            }
            g.sttModels.installNow(id)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SttModelManager.WifiRequiredException) {
            Result.retry()
        } catch (_: Exception) {
            Result.failure()
        }
    }

    private fun foregroundInfo(id: String): ForegroundInfo {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        return ForegroundInfo(
            Notifications.PROGRESS_ID,
            Notifications.progress(applicationContext, "전사 모델 준비 중", id),
            type,
        )
    }
}
