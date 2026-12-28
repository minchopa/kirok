package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelManager
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttSupportSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File

/**
 * The speaker embedding model of voice fingerprints. It lives in the store of the on-device transcription models and is
 * installed by its WorkManager job ([SttModelManager]): CAM++ is the same file speaker separation uses, so it is
 * downloaded once, and leaving the screen does not stop it.
 */
class VoiceModelManager(private val store: SttModelManager) {
    fun modelFile(spec: VoiceModelSpec): File = File(store.supportDir(spec.storeId), spec.fileName)

    fun isReady(spec: VoiceModelSpec): Boolean = store.isSupportReady(spec.storeId)

    /** [isReady] after bringing over the file of an older version. */
    suspend fun prepare(spec: VoiceModelSpec): Boolean {
        store.adoptLegacy(spec.storeId)
        return isReady(spec)
    }

    fun installing(spec: VoiceModelSpec): Boolean = !isReady(spec) && store.states.value[spec.storeId].installing()

    fun install(spec: VoiceModelSpec) = store.enqueueInstall(spec.storeId)

    fun cancel(spec: VoiceModelSpec) = store.cancel(spec.storeId)

    fun observe(spec: VoiceModelSpec): Flow<ModelState> = store.states.map { states ->
        if (isReady(spec)) ModelState.Ready else states[spec.storeId]?.takeIf { it != ModelState.Ready } ?: ModelState.Absent
    }

    /** Emits at once and whenever a model was installed or removed; ask [isReady] then. */
    fun anyChange(): Flow<Unit> = store.states.map { }

    companion object {
        /** Where versions before v0.11.0 kept a model: `filesDir/models/<id>.onnx`. */
        fun legacyFile(filesDir: File, storeId: String): File? =
            VoiceModels.candidates.firstOrNull { it.storeId == storeId }?.let { File(File(filesDir, "models"), "${it.id}.onnx") }

        /** The candidates as installable support models (CAM++ is in the bundled catalog already). */
        val SUPPORT: List<SttSupportSpec> = VoiceModels.candidates.map {
            SttSupportSpec(
                id = it.storeId, label = it.displayName, family = "speaker_embedding", url = it.url, sha256 = it.sha256,
                downloadBytes = it.sizeBytes, installedBytes = it.sizeBytes, files = mapOf("model" to it.fileName),
                license = it.license, licenseUrl = it.licenseUrl,
            )
        }
    }
}

/** On its way: it needs no other tap. */
internal fun ModelState?.installing(): Boolean = when (this) {
    ModelState.Queued, is ModelState.Downloading, ModelState.Verifying, ModelState.Extracting, ModelState.WaitingWifi -> true
    else -> false
}
