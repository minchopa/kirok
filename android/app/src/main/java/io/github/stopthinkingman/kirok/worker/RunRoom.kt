package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.network.stt.SendRun
import io.github.stopthinkingman.kirok.network.stt.SttEngineId

/**
 * Without its foreground service a run is ended by the system after ten minutes, and a request that is out then is lost though
 * it may have been paid for. So only what will be over by then is begun. Estimates, on the slow side.
 */
internal object RunRoom {
    const val RUN_MS = 9 * 60_000L
    /** Not even a whole run is enough: how often it waits for one with a service before the user is asked. */
    const val MAX_LATE = 3
    /** A run that has only just begun: another one would not have more time. */
    private const val FRESH_MS = 60_000L
    const val NEXT_RUN_MS = 1_000L
    const val LATER_MS = 15 * 60_000L
    const val REASON = "앱을 쓰지 않는 동안 보낼 시간이 모자라 잠시 뒤 다시 시도합니다"
    const val STOPPED = "파일이 커서 앱을 쓰지 않는 동안에는 끝까지 보낼 수 없습니다. \"다시 보내기\"를 누르면 지금 보냅니다."

    private const val BYTES_PER_MS = 250L
    /** What the app makes for MAI: 46 minutes were 11.5 MB (2026-12). */
    private const val MADE_PER_SECOND = 4_200L

    fun needMs(engine: SttEngineId, bytes: Long, audioMs: Long, at: SendRun.Room): Long {
        val make = audioMs / 60
        if (at == SendRun.Room.CUT) return 30_000 + make
        val sound = if (engine == SttEngineId.MAI_2_5) audioMs / 1000 * MADE_PER_SECOND else bytes
        val upload = sound / BYTES_PER_MS
        return 30_000 + when (engine) {
            // Once Gemini has it the run may end.
            SttEngineId.GEMINI -> if (at == SendRun.Room.LEAVE) 0 else 30_000 + upload
            SttEngineId.MAI_2_5 -> upload + audioMs / 40 + if (at == SendRun.Room.START) make else 0
            else -> upload + audioMs / 10
        }
    }

    enum class Fit { GO, NEXT_RUN, NEVER }

    /** [begunMs]: how far the run was when it came to this recording. */
    fun fit(service: Boolean, elapsedMs: Long, needMs: Long, begunMs: Long): Fit = when {
        service || elapsedMs + needMs <= RUN_MS -> Fit.GO
        needMs <= RUN_MS && begunMs > FRESH_MS -> Fit.NEXT_RUN
        else -> Fit.NEVER
    }
}
