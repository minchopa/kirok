package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.gemini.DIARIZATION_MAX_MS

object SttRouter {
    fun resolve(durationMs: Long, hasGeminiKey: Boolean, hasMaiKey: Boolean, preferCost: Boolean): SttEngineId? = when {
        !hasGeminiKey -> if (hasMaiKey) SttEngineId.MAI_2_5 else null
        !hasMaiKey || durationMs > MAI_MAX_MS -> SttEngineId.GEMINI
        durationMs <= DIARIZATION_MAX_MS && !preferCost -> SttEngineId.GEMINI
        else -> SttEngineId.MAI_2_5
    }
}
