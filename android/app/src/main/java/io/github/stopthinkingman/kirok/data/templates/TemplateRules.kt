package io.github.stopthinkingman.kirok.data.templates

import io.github.stopthinkingman.kirok.data.db.SummaryTemplateEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Editor validation + text sharing of user templates (V3_PLAUD_PLAN.md §6.2). Pure. */
object TemplateRules {
    /** Bridge `language` allow-list ("" = same as the transcript). */
    val LANGUAGES = listOf("" to "전사문과 같게", "ko" to "한국어", "en" to "영어", "ja" to "일본어", "zh" to "중국어", "es" to "스페인어", "fr" to "프랑스어", "de" to "독일어")
    private val listSer = ListSerializer(String.serializer())
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun errors(name: String, instructions: String, sections: List<String>, language: String): List<String> = buildList {
        val n = name.trim()
        if (n.isEmpty()) add("이름을 입력하세요")
        if (n.length > SummaryTemplateEntity.MAX_NAME) add("이름은 ${SummaryTemplateEntity.MAX_NAME}자까지입니다")
        val i = instructions.trim()
        if (i.isEmpty()) add("무엇을 뽑을지 적어 주세요")
        if (i.length > SummaryTemplateEntity.MAX_INSTRUCTIONS) add("지침은 ${SummaryTemplateEntity.MAX_INSTRUCTIONS}자까지입니다")
        val s = sections.map { it.trim() }.filter { it.isNotEmpty() }
        if (s.size > SummaryTemplateEntity.MAX_SECTIONS) add("섹션은 ${SummaryTemplateEntity.MAX_SECTIONS}개까지입니다")
        if (s.any { it.length > SummaryTemplateEntity.MAX_SECTION }) add("섹션 이름은 ${SummaryTemplateEntity.MAX_SECTION}자까지입니다")
        if (LANGUAGES.none { it.first == language }) add("지원하지 않는 언어입니다")
    }

    fun build(base: SummaryTemplateEntity?, name: String, icon: String, instructions: String, sections: List<String>, language: String, mindmap: Boolean, now: Long): SummaryTemplateEntity {
        val clean = sections.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val e = (base ?: SummaryTemplateEntity(name = "", instructions = "", createdAtMs = now)).copy(
            name = name.trim(), icon = icon, instructions = instructions.trim(),
            sectionsJson = json.encodeToString(listSer, clean), language = language, includeMindmap = mindmap, updatedAtMs = now,
        )
        return e
    }

    fun encodeSections(list: List<String>): String = json.encodeToString(listSer, list)

    fun sections(t: SummaryTemplateEntity): List<String> = runCatching { json.decodeFromString(listSer, t.sectionsJson) }.getOrDefault(emptyList())

    @Serializable
    data class Shared(
        val v: Int = 1,
        val type: String = TYPE,
        val name: String,
        val instructions: String,
        val sections: List<String> = emptyList(),
        val language: String = "",
        @SerialName("include_mindmap") val includeMindmap: Boolean = true,
    )

    const val TYPE = "kirok-template"

    fun export(t: SummaryTemplateEntity): String =
        json.encodeToString(Shared.serializer(), Shared(name = t.name, instructions = t.instructions, sections = sections(t), language = t.language, includeMindmap = t.includeMindmap))

    /** Pasted text → template fields (shown in full before saving: someone else wrote these instructions). */
    fun import(text: String): Shared? {
        val s = runCatching { json.decodeFromString(Shared.serializer(), text.trim()) }.getOrNull() ?: return null
        if (s.type != TYPE) return null
        if (errors(s.name, s.instructions, s.sections, s.language).isNotEmpty()) return null
        return s
    }
}
