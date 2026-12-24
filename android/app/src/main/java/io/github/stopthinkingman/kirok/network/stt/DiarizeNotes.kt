package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions

/** Why a transcript has no speakers, for `Transcript.diarizeNote`. On-device transcription writes its own. */
object DiarizeNotes {
    enum class Reason { TOO_LONG, NOT_FOUND, DURATION_UNKNOWN, PC_LOCAL }

    /** [requested]: speakers were asked for. Null: there are speakers, or the engine explains itself. */
    fun reason(engine: SttEngineId, durationMs: Long, diarizeMaxMs: Long?, requested: Boolean, diarized: Boolean): Reason? = when {
        diarized || engine == SttEngineId.ON_DEVICE -> null
        engine == SttEngineId.LOCAL_COHERE -> Reason.PC_LOCAL
        durationMs <= 0 -> Reason.DURATION_UNKNOWN
        !requested && diarizeMaxMs != null && durationMs > diarizeMaxMs -> Reason.TOO_LONG
        else -> Reason.NOT_FOUND
    }

    fun forRemote(engine: SttEngineId, durationMs: Long, diarizeMaxMs: Long?, requested: Boolean, diarized: Boolean): String? =
        when (reason(engine, durationMs, diarizeMaxMs, requested, diarized)) {
            null -> null
            Reason.TOO_LONG -> "${diarizeMaxMs!! / 60_000}분이 넘는 녹음이라 ${if (engine == SttEngineId.MAI_2_5) "MAI" else "Gemini"} 화자 분리를 쓰지 못했습니다"
            Reason.NOT_FOUND -> "화자를 구분하지 못했습니다"
            Reason.DURATION_UNKNOWN -> "녹음 길이를 알 수 없어 화자 분리를 건너뛰었습니다"
            Reason.PC_LOCAL -> "PC 로컬 전사는 화자 분리를 지원하지 않습니다"
        }

    /** The note of a transcript without speakers; one made before notes existed is explained by its engine and length. */
    fun of(t: Transcript, durationMs: Long): String {
        t.diarizeNote?.let { return it }
        val wire = t.engine.orEmpty()
        val engine = when {
            wire.startsWith("ondevice") -> SttEngineId.ON_DEVICE
            wire.startsWith("cohere") -> SttEngineId.LOCAL_COHERE
            wire.contains("mai-", ignoreCase = true) -> SttEngineId.MAI_2_5
            else -> SttEngineId.GEMINI
        }
        val max = engine.caps.diarizeMaxMs
        return forRemote(engine, durationMs, max, TranscriptionOptions(durationMs, diarizeMaxMs = max).diarize, diarized = false)
            ?: "화자를 나누지 않은 전사입니다"
    }
}
