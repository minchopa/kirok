package io.github.stopthinkingman.kirok.network.stt.ondevice

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    /** Support models outside the catalog (the other voice fingerprint models). */
    private val extraSupport: List<SttSupportSpec> = emptyList(),
    /** Where an older version kept the file of a support model. */
    private val legacyFile: (id: String) -> File? = { null },
    /** The support model voice fingerprints need right now, null while they are off. */
    private val voiceModel: suspend () -> String? = { null },
    private val wifiOnly: suspend () -> Boolean,
) {
    val baseDir: File get() = File(context.filesDir, "stt-models")
    private val downloader = SttDownloader(baseDir, http)
    private val locks = HashMap<String, Mutex>()
    private val inUse = HashMap<String, Int>()
    private val shown = ModelStates()
    val states: StateFlow<Map<String, ModelState>> = shown.flow

    private fun lockFor(id: String): Mutex = synchronized(locks) { locks.getOrPut(id) { Mutex() } }

    fun modelDir(id: String): File = File(baseDir, id)
    fun supportDir(id: String): File = File(baseDir, id)

    fun isSupportReady(id: String): Boolean {
        val spec = support(id) ?: return false
        return downloader.isReady(id, spec.requiredFiles, spec.exactBytes)
    }

    private fun support(id: String): SttSupportSpec? = catalog.support(id) ?: extraSupport.firstOrNull { it.id == id }

    /** Brings over the file of an older version; does nothing once it is gone. */
    suspend fun adoptLegacy(id: String) {
        val spec = support(id) ?: return
        if (legacyFile(id)?.isFile == true) lockFor(id).withLock { adoptLocked(spec) }
    }

    private suspend fun adoptLocked(spec: SttSupportSpec) = withContext(Dispatchers.IO) {
        val name = spec.files.values.singleOrNull()
        val old = legacyFile(spec.id)
        if (name != null && old != null) ModelFileMover.adopt(old, File(supportDir(spec.id), name), spec.downloadBytes, spec.sha256)
    }

    fun isReady(id: String): Boolean {
        val spec = catalog.model(id) ?: return false
        return downloader.isReady(id, spec.requiredFiles, spec.exactBytes) && spec.requires.all { isSupportReady(it) }
    }

    fun stateOf(id: String): ModelState = shown[id] ?: if (isReady(id) || isSupportReady(id)) ModelState.Ready else ModelState.Absent

    fun updateState(id: String, state: ModelState) = shown.set(id, state)

    /** The two models that separate speakers; the voice fingerprint uses the second one as well. */
    fun isDiarizeReady(): Boolean = DIARIZE_MODELS.all(::isSupportReady)

    /** Both models are in the catalog of this build; without them nothing about it is offered. */
    val canDiarize: Boolean get() = DIARIZE_MODELS.all { catalog.support(it) != null }

    fun diarizeDownloadBytes(): Long = DIARIZE_MODELS.filterNot(::isSupportReady).sumOf { catalog.support(it)?.downloadBytes ?: 0L }

    fun enqueueDiarizeInstall() = DIARIZE_MODELS.filterNot(::isSupportReady).forEach(::enqueueInstall)

    /** One state for the pair: what is missing decides. */
    fun diarizeState(states: Map<String, ModelState>): ModelState {
        val each = DIARIZE_MODELS.map { states[it] ?: stateOf(it) }
        return each.firstOrNull { it is ModelState.Failed } ?: each.firstOrNull { it is ModelState.Downloading }
            ?: each.firstOrNull { it != ModelState.Ready } ?: ModelState.Ready
    }

    @Volatile private var separating = 0

    /** The diarization models are being read; they are not deleted meanwhile. */
    @Synchronized fun beginSeparation() { separating++ }
    @Synchronized fun endSeparation() { separating-- }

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
        val waiting = states.value.filterValues { it == ModelState.WaitingWifi }.keys
        waiting.forEach { WorkScheduler.enqueueModelDownload(context, it) }
    }

    /** A transcription model with everything it needs, or just one support model. */
    fun enqueueInstall(id: String) {
        if (catalog.model(id) == null && support(id) == null) return
        if (isReady(id) || isSupportReady(id)) { updateState(id, ModelState.Ready); return }
        shown.queued(id)
        WorkScheduler.enqueueModelDownload(context, id)
    }

    fun cancel(id: String) {
        WorkScheduler.cancelModelDownload(context, id)
        shown.cancel(id)
    }

    @Synchronized
    private fun inUseCount(id: String): Int = inUse[id] ?: 0

    @Synchronized
    private fun modelsInUse(): Set<String> = inUse.keys.toSet()

    suspend fun delete(id: String): Boolean {
        if (catalog.model(id) == null && support(id) == null) return false
        if (inUseCount(id) > 0) throw SttModelInUseException("전사 중인 모델은 삭제할 수 없습니다")
        if (separating > 0 && id in DIARIZE_MODELS) throw SttModelInUseException("화자 분리 중인 모델은 삭제할 수 없습니다")
        supportDeleteBlock(id, catalog, voiceModel(), modelsInUse())?.let { throw SttModelInUseException(it) }
        WorkScheduler.cancelModelDownload(context, id)
        deleteModelFiles(baseDir, id)
        shown.cancel(id)
        return true
    }

    internal suspend fun installNow(id: String) {
        val spec = catalog.model(id) ?: return installSupportNow(id)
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
                for (s in supports) if (!isSupportReady(s.id)) installSupport(s, id)
                shown.progress(id, ModelState.Queued)
                downloader.install(
                    id = spec.id, url = spec.url, sha256 = spec.sha256, downloadBytes = spec.downloadBytes,
                    installedBytes = spec.installedBytes, files = spec.files, notices = spec.notices,
                    onProgress = { done, total -> shown.progress(id, ModelState.Downloading(done, total)) },
                    onPhase = { phase ->
                        shown.progress(id, when (phase) {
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
                shown.stopped(id)
                throw e
            } catch (e: WifiRequiredException) {
                throw e
            } catch (e: Exception) {
                updateState(id, ModelState.Failed(e.message ?: "모델을 설치하지 못했습니다"))
                throw e
            }
        }
    }

    /** Two installs may need the same support model; the second finds it ready. Progress is shown under [stateId]. */
    private suspend fun installSupport(s: SttSupportSpec, stateId: String) = lockFor(s.id).withLock {
        adoptLocked(s)
        if (isSupportReady(s.id)) { if (s.id != stateId) updateState(s.id, ModelState.Ready); return@withLock }
        shown.progress(stateId, ModelState.Queued)
        downloader.install(
            id = s.id, url = s.url, sha256 = s.sha256, downloadBytes = s.downloadBytes,
            installedBytes = s.installedBytes, files = s.files, notices = s.notices,
            onProgress = { done, total -> shown.progress(stateId, ModelState.Downloading(done, total)) },
            onPhase = { phase ->
                if (phase == SttDownloadPhase.DOWNLOADING) shown.progress(stateId, ModelState.Downloading(0, s.downloadBytes))
            },
        )
        // It may be shown on its own too, waiting or failed from an earlier try.
        if (s.id != stateId) updateState(s.id, ModelState.Ready)
        adoptLocked(s) // an unusable file of an older version goes once the new one is in place
    }

    private suspend fun installSupportNow(id: String) {
        val spec = support(id) ?: run {
            updateState(id, ModelState.Failed("알 수 없는 모델입니다"))
            return
        }
        adoptLegacy(id)
        if (isSupportReady(id)) { updateState(id, ModelState.Ready); return }
        if (!io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowedNow(wifiOnly) { NetworkGate.route(context) }) {
            updateState(id, ModelState.WaitingWifi)
            throw WifiRequiredException()
        }
        if (!hasEnoughSpace(freeBytes(baseDir), listOf(spec.downloadBytes to spec.installedBytes))) {
            updateState(id, ModelState.Failed("저장 공간이 부족합니다. 기기 저장 공간을 비워 주세요"))
            throw SttInstallException("저장 공간이 부족합니다")
        }
        try {
            installSupport(spec, id)
            updateState(id, ModelState.Ready)
        } catch (e: CancellationException) {
            shown.stopped(id)
            throw e
        } catch (e: Exception) {
            updateState(id, ModelState.Failed("모델을 내려받지 못했습니다"))
            throw e
        }
    }

    class WifiRequiredException : Exception("Wi-Fi에 연결되면 모델을 내려받습니다")
    class SttInstallException(message: String) : Exception(message)

    companion object {
        val DIARIZE_MODELS = listOf("pyannote-segmentation-3.0", "campplus-zh-cn-16k-common")
        const val DISK_MARGIN_BYTES = 128L * 1024 * 1024

        /** Why the support model [id] must stay, or null: voice fingerprints or a running transcription need it. */
        fun supportDeleteBlock(id: String, catalog: SttCatalog, voiceModel: String?, modelsInUse: Set<String>): String? = when {
            id == voiceModel -> "음성 지문이 켜져 있어 삭제할 수 없습니다. 음성 지문을 먼저 꺼 주세요"
            modelsInUse.any { m -> catalog.requiredSupport(m).any { it.id == id } } -> "전사 중인 모델은 삭제할 수 없습니다"
            else -> null
        }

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
            // Transcripts that waited for these models: queued once, whichever download was the last.
            g.separation.modelsInstalled()
            // Names saved before the voice model was there. Learned while this job keeps the process alive.
            g.voiceLearner.learnPendingInBackground().join()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SttModelManager.WifiRequiredException) {
            Result.retry()
        } catch (e: Exception) {
            ErrorReporter.report(
                ReportDomain.TRANSCRIBE_ONDEVICE, if (e is SttHashException) ReportCode.HASH_MISMATCH else ReportCode.DOWNLOAD_FAILED,
                throwable = e, engineModel = g.sttCatalog.model(id)?.let { ReportCodes.model(it.id) },
            )
            Result.failure()
        }
    }

    private fun foregroundInfo(id: String): ForegroundInfo {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        return ForegroundInfo(
            Notifications.PROGRESS_ID,
            Notifications.progress(applicationContext, if (applicationContext.graph.sttCatalog.model(id) != null) "전사 모델 준비 중" else "음성 모델 준비 중", id),
            type,
        )
    }
}
