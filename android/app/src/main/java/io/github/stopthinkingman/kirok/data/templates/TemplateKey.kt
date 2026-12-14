package io.github.stopthinkingman.kirok.data.templates

import io.github.stopthinkingman.kirok.data.model.RecordingType

/** `builtin:<wire>` | `custom:<id>` (V3_PLAUD_PLAN.md §5.2). */
sealed interface TemplateKey {
    val key: String

    data class Builtin(val type: RecordingType) : TemplateKey {
        override val key get() = "builtin:${type.wire}"
    }

    data class Custom(val id: Long) : TemplateKey {
        override val key get() = "custom:$id"
    }

    companion object {
        fun parse(key: String?): TemplateKey? {
            if (key.isNullOrBlank()) return null
            return when {
                key.startsWith("builtin:") -> RecordingType.entries.firstOrNull { it.wire == key.removePrefix("builtin:") && it != RecordingType.CUSTOM }?.let(::Builtin)
                key.startsWith("custom:") -> key.removePrefix("custom:").toLongOrNull()?.takeIf { it > 0 }?.let(::Custom)
                else -> null
            }
        }

        fun of(type: RecordingType) = Builtin(type)
    }
}
