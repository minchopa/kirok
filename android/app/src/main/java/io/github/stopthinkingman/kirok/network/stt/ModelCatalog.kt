package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.gemini.DIARIZATION_MAX_MS
import io.github.stopthinkingman.kirok.network.gemini.TRANSCRIBE_MODEL
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ModelSpec(
    val id: String,
    val label: String = "",
    val openRouterId: String? = null,
    val azureModel: String? = null,
    val microsPerMinute: Long = 3200,
    val diarizeMaxMs: Long? = null,
    val maxAudioMs: Long? = null,
    val minAppVersion: Int = 1,
) {
    val displayLabel: String get() = label.ifBlank { id }
}

@Serializable
data class EngineCatalog(
    val defaultModel: String,
    val models: List<ModelSpec>,
)

@Serializable
data class ModelCatalog(
    val schemaVersion: Int = SUPPORTED_SCHEMA,
    val gemini: EngineCatalog = EngineCatalog(BUILTIN_GEMINI.id, listOf(BUILTIN_GEMINI)),
    val mai: EngineCatalog = EngineCatalog(BUILTIN_MAI.id, listOf(BUILTIN_MAI)),
) {
    fun defaultGemini(): ModelSpec =
        gemini.models.firstOrNull { it.id == gemini.defaultModel }
            ?: gemini.models.firstOrNull()
            ?: BUILTIN_GEMINI

    fun defaultMai(): ModelSpec =
        mai.models.firstOrNull { it.id == mai.defaultModel }
            ?: mai.models.firstOrNull()
            ?: BUILTIN_MAI

    fun resolveGemini(override: String): ModelSpec {
        val trimmed = override.trim()
        if (trimmed.isEmpty() || !validModelId(trimmed)) return defaultGemini()
        gemini.models.firstOrNull { it.id == trimmed }?.let { return it }
        val base = defaultGemini()
        return base.copy(id = trimmed, label = trimmed)
    }

    fun resolveMai(override: String): ModelSpec {
        val trimmed = override.trim()
        if (trimmed.isEmpty() || !validModelId(trimmed)) return defaultMai()
        mai.models.firstOrNull {
            it.id == trimmed || it.openRouterId == trimmed || it.azureModel == trimmed
        }?.let { return it }
        val base = defaultMai()
        return base.copy(id = trimmed, label = trimmed, openRouterId = trimmed, azureModel = trimmed)
    }

    companion object {
        const val SUPPORTED_SCHEMA = 1
        const val DEFAULT_URL = "https://raw.githubusercontent.com/Stopthinkingman/kirok/main/models.json"
        const val REFRESH_INTERVAL_MS = 24L * 60 * 60 * 1000
        private const val MAX_MICROS_PER_MINUTE = 10_000_000L

        private val MODEL_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}$")

        val BUILTIN_GEMINI = ModelSpec(
            id = TRANSCRIBE_MODEL,
            label = "Gemini Transcribe 1",
            microsPerMinute = 3200,
            diarizeMaxMs = DIARIZATION_MAX_MS,
            maxAudioMs = null,
            minAppVersion = 1,
        )

        val BUILTIN_MAI = ModelSpec(
            id = "mai-transcribe-2.5",
            label = "MAI-Transcribe 2.5",
            openRouterId = "microsoft/mai-transcribe-2.5",
            azureModel = "MAI-Transcribe-2.5",
            microsPerMinute = 1667,
            diarizeMaxMs = MAI_MAX_MS,
            maxAudioMs = MAI_MAX_MS,
            minAppVersion = 1,
        )

        val BUILTIN = ModelCatalog(
            schemaVersion = SUPPORTED_SCHEMA,
            gemini = EngineCatalog(BUILTIN_GEMINI.id, listOf(BUILTIN_GEMINI)),
            mai = EngineCatalog(BUILTIN_MAI.id, listOf(BUILTIN_MAI)),
        )

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun validModelId(id: String): Boolean = MODEL_ID_REGEX.matches(id)

        private fun validSpec(spec: ModelSpec, appVersion: Int): Boolean {
            if (spec.minAppVersion > appVersion) return false
            if (!validModelId(spec.id)) return false
            if (spec.openRouterId != null && !validModelId(spec.openRouterId)) return false
            if (spec.azureModel != null && !validModelId(spec.azureModel)) return false
            if (spec.microsPerMinute !in 0..MAX_MICROS_PER_MINUTE) return false
            if (spec.diarizeMaxMs != null && spec.diarizeMaxMs <= 0) return false
            if (spec.maxAudioMs != null && spec.maxAudioMs <= 0) return false
            return true
        }

        private fun sanitizeEngine(raw: EngineCatalog, fallback: EngineCatalog, appVersion: Int): EngineCatalog {
            val valid = raw.models.filter { validSpec(it, appVersion) }.distinctBy { it.id }
            if (valid.isEmpty()) return fallback
            val defaultId = raw.defaultModel.takeIf { id -> valid.any { it.id == id } } ?: valid.first().id
            return EngineCatalog(defaultModel = defaultId, models = valid)
        }

        /** Parses and validates remote catalog JSON for [appVersion]. Returns null on invalid or unsupported schema. */
        fun parse(raw: String, appVersion: Int): ModelCatalog? {
            if (raw.isBlank()) return null
            val parsed = runCatching { json.decodeFromString(serializer(), raw) }.getOrNull() ?: return null
            if (parsed.schemaVersion !in 1..SUPPORTED_SCHEMA) return null
            return ModelCatalog(
                schemaVersion = parsed.schemaVersion,
                gemini = sanitizeEngine(parsed.gemini, BUILTIN.gemini, appVersion),
                mai = sanitizeEngine(parsed.mai, BUILTIN.mai, appVersion),
            )
        }
    }
}
