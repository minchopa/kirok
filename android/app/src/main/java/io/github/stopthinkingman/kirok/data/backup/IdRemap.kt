package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.ask.CrossAnswerJson
import io.github.stopthinkingman.kirok.data.ask.CrossScope
import io.github.stopthinkingman.kirok.data.summaries.AutoRule
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import kotlinx.serialization.json.Json

/**
 * Old id (in the backup) → id on this device (§6.3 "ID 재배치"). On an empty device every map is the identity. JSON
 * that carries ids is read with the app's own serializers, rewritten and written back.
 */
class IdRemap {
    val recordings = HashMap<Long, Long>()
    val templates = HashMap<Long, Long>()
    val collections = HashMap<Long, Long>()
    val sources = HashMap<Long, Long>()
    val voiceProfiles = HashMap<Long, Long>()

    private val lenient = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    private val strict = Json { ignoreUnknownKeys = true }

    fun recording(old: Long?): Long? = old?.let { recordings[it] }
    fun collection(old: Long?): Long? = old?.let { collections[it] }
    fun source(old: Long?): Long? = old?.let { sources[it] }
    fun voiceProfile(old: Long?): Long? = old?.let { voiceProfiles[it] }

    /** `custom:<id>` → the restored template; built-ins unchanged; a custom key without a mapping → null (dropped). */
    fun templateKey(key: String?): String? {
        val k = TemplateKey.parse(key) ?: return null
        return when (k) {
            is TemplateKey.Builtin -> k.key
            is TemplateKey.Custom -> templates[k.id]?.let { TemplateKey.Custom(it).key }
        }
    }

    /** Summary rows must keep a key (unique per recording); an unknown custom id keeps its text (the chip keeps its name). */
    fun summaryTemplateKey(key: String): String = templateKey(key) ?: key

    /** `AutoRule` JSON (`watch_sources.extraTemplateKeys`, `v3_global_auto_rule`): keys remapped, unknown ones dropped. */
    fun autoRule(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val rule = runCatching { strict.decodeFromString(AutoRule.serializer(), raw) }.getOrNull() ?: return null
        val keys = rule.keys.mapNotNull(::templateKey).distinct()
        if (keys.isEmpty()) return null
        return strict.encodeToString(AutoRule.serializer(), rule.copy(keys = keys))
    }

    /** `ask_threads.scopeJson`; null when it cannot be read (the thread is skipped and counted). */
    fun scope(raw: String): String? {
        val s = runCatching { strict.decodeFromString(CrossScope.serializer(), raw) }.getOrNull() ?: return null
        val mapped = s.copy(
            collectionId = s.collectionId?.let { collections[it] },
            ids = s.ids.mapNotNull { recordings[it] },
        )
        return strict.encodeToString(CrossScope.serializer(), mapped)
    }

    /** `ask_thread_messages.citationsJson`; citations of a recording that has no mapping are dropped. */
    fun citations(raw: String?): String? {
        if (raw.isNullOrBlank()) return raw
        val a = runCatching { lenient.decodeFromString(CrossAnswerJson.serializer(), raw) }.getOrNull() ?: return null
        val kept = a.citations.mapNotNull { c -> recordings[c.recordingId]?.let { c.copy(recordingId = it) } }
        return strict.encodeToString(CrossAnswerJson.serializer(), a.copy(citations = kept))
    }

    companion object {
        /** `moments.photoPath` (relative to `filesDir/attachments`) for a restored photo: app-made name only (B7). */
        fun photoPath(recordingId: Long, uuid: String): String {
            require(uuid.matches(Regex("^[0-9a-f-]{36}$")))
            return "$recordingId/$uuid.jpg"
        }
    }
}
