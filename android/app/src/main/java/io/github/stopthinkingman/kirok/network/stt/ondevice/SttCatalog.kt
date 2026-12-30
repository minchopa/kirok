package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SttModelSpec(
    val id: String,
    val label: String = "",
    val family: String = "",
    val engineType: String = "",
    val languages: List<String> = emptyList(),
    val korean: Boolean = false,
    val englishOnly: Boolean = false,
    val recommended: Boolean = false,
    val url: String,
    val sha256: String,
    val downloadBytes: Long,
    val installedBytes: Long,
    val files: Map<String, String> = emptyMap(),
    val notices: List<String> = emptyList(),
    val timestamps: String = "none",
    val streamingOnly: Boolean = false,
    val license: String = "",
    val licenseUrl: String = "",
    val attribution: String = "",
    val targets: List<String> = listOf("android"),
    val hidden: Boolean = false,
    val hiddenFlavors: List<String> = emptyList(),
    val hiddenReason: String? = null,
    val slowWarning: Boolean = false,
    val estimatedRtf: Double? = null,
    val requires: List<String> = emptyList(),
    /** Hard upper bound of one VAD/recognizer segment (SenseVoice/Whisper < 30 s). */
    val maxSegmentMs: Int = 20_000,
    /** Segments shorter than this are zero-padded before recognition (Nemotron streaming). */
    val minSegmentMs: Int = 0,
    /** Its engine is not in the 32-bit library. */
    val only64Bit: Boolean = false,
) {
    fun visibleIn(flavor: String): Boolean = !hidden && flavor !in hiddenFlavors

    /** Every file that must exist inside the installed model directory. */
    val requiredFiles: List<String> get() = files.values + notices

    /** Size of the installed file when there is just one, else null. */
    val exactBytes: Long? get() = SttArchive.exactBytes(url, downloadBytes, installedBytes)
}

@Serializable
data class SttSupportSpec(
    val id: String,
    val label: String = "",
    val family: String = "",
    val url: String,
    val sha256: String,
    val downloadBytes: Long,
    val installedBytes: Long,
    val files: Map<String, String> = emptyMap(),
    val notices: List<String> = emptyList(),
    val license: String = "",
    val licenseUrl: String = "",
    val attribution: String = "",
    val requires: List<String> = emptyList(),
) {
    val requiredFiles: List<String> get() = files.values + notices

    /** Size of the installed file when there is just one, else null. */
    val exactBytes: Long? get() = SttArchive.exactBytes(url, downloadBytes, installedBytes)
}

@Serializable
data class SttCatalog(
    val schemaVersion: Int = SUPPORTED_SCHEMA,
    val defaults: Map<String, String> = emptyMap(),
    val models: List<SttModelSpec> = emptyList(),
    val support: List<SttSupportSpec> = emptyList(),
) {
    /** Without the models this process cannot run. */
    fun runnable(is64Bit: Boolean): SttCatalog = if (is64Bit) this else copy(models = models.filterNot { it.only64Bit })

    fun model(id: String): SttModelSpec? = models.firstOrNull { it.id == id }
    fun support(id: String): SttSupportSpec? = support.firstOrNull { it.id == id }

    /** Models shown for a flavor, Korean-capable first (the UI folds the English-only group). */
    fun visibleModels(flavor: String): List<SttModelSpec> =
        models.filter { it.visibleIn(flavor) }.sortedWith(compareByDescending<SttModelSpec> { it.korean }.thenBy { it.recommended.not() })

    /** Default model id for a flavor: declared default if visible, otherwise the first visible model. */
    fun defaultModelId(flavor: String): String? {
        val declared = defaults[flavor]
        val visible = models.filter { it.visibleIn(flavor) }
        return visible.firstOrNull { it.id == declared }?.id
            ?: visible.firstOrNull { it.recommended }?.id
            ?: visible.firstOrNull()?.id
    }

    fun resolveModelId(selected: String, flavor: String): String {
        val id = if (selected.isNotBlank()) selected else defaultModelId(flavor).orEmpty()
        return if (model(id)?.visibleIn(flavor) == true) id else defaultModelId(flavor).orEmpty()
    }

    fun resolveModel(selected: String, flavor: String): SttModelSpec? = model(resolveModelId(selected, flavor))

    /** The "recommended" badge follows the catalog's per-flavor default model. */
    fun isDefaultModel(id: String, flavor: String): Boolean = id == defaultModelId(flavor)

    /** Required support specs reachable from [id], including their own dependencies, in installation order. */
    fun requiredSupport(id: String): List<SttSupportSpec> {
        val out = LinkedHashMap<String, SttSupportSpec>()
        val start = model(id)?.requires.orEmpty()
        fun add(deps: List<String>, seen: MutableSet<String>) {
            for (dep in deps) {
                if (!seen.add(dep)) continue
                val spec = support(dep) ?: continue
                add(spec.requires, seen)
                out[dep] = spec
            }
        }
        add(start, mutableSetOf())
        return out.values.toList()
    }

    companion object {
        const val SUPPORTED_SCHEMA = 1
        const val ASSET_NAME = "stt-catalog.json"
        private const val MAX_BYTES = 8L * 1024 * 1024 * 1024

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val ID = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$")
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val SAFE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

        fun load(context: Context): SttCatalog =
            context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { read ->
                parse(read.readText())?.runnable(android.os.Process.is64Bit()) ?: error("내장 STT 모델 목록이 올바르지 않습니다")
            }

        fun parse(raw: String): SttCatalog? {
            val c = runCatching { json.decodeFromString(serializer(), raw) }.getOrNull() ?: return null
            if (c.schemaVersion != SUPPORTED_SCHEMA) return null
            val ids = c.models.map { it.id } + c.support.map { it.id }
            if (ids.any { !ID.matches(it) } || ids.distinct().size != ids.size) return null
            if (c.models.isEmpty()) return null
            for (m in c.models) {
                if (!validSource(m.url, m.sha256, m.downloadBytes, m.installedBytes)) return null
                if (!validFiles(m.files, m.notices)) return null
                if (m.requires.any { dep -> c.support.none { it.id == dep } }) return null
                if (m.hiddenFlavors.any { !SAFE_NAME.matches(it) }) return null
                if (m.maxSegmentMs !in 1_000..60_000 || m.minSegmentMs !in 0..5_000 || m.minSegmentMs > m.maxSegmentMs) return null
            }
            for (s in c.support) {
                if (!validSource(s.url, s.sha256, s.downloadBytes, s.installedBytes)) return null
                if (!validFiles(s.files, s.notices)) return null
                if (s.requires.any { dep -> c.support.none { it.id == dep } }) return null
            }
            if (c.defaults.values.any { id -> c.models.none { it.id == id } }) return null
            return c
        }

        private fun validSource(url: String, sha: String, downloadBytes: Long, installedBytes: Long): Boolean =
            url.startsWith("https://") && SHA.matches(sha) &&
                downloadBytes in 1..MAX_BYTES && installedBytes in 1..MAX_BYTES

        private fun validFiles(files: Map<String, String>, notices: List<String>): Boolean =
            files.isNotEmpty() && files.keys.all { SAFE_NAME.matches(it) } &&
                (files.values + notices).all { SAFE_NAME.matches(it) } &&
                (files.values + notices).distinct().size == files.values.size + notices.size
    }
}
