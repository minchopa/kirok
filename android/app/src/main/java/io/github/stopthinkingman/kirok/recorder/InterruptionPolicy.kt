package io.github.stopthinkingman.kirok.recorder

/**
 * §5.6 — calls and other apps taking the microphone, without READ_PHONE_STATE. Inputs are the audio mode
 * (`AudioManager.MODE_*` as ints so this stays pure) and `AudioRecordingConfiguration.isClientSilenced()`.
 * Audio-focus loss alone never pauses (music would trigger it).
 *
 * Policy: interruption → auto pause + mark "통화로 일시정지"; all clear for [resumeDelayMs] → auto resume + mark
 * "재개" (§11-3 default). A pause the user made is never auto-resumed.
 */
class InterruptionPolicy(private val resumeDelayMs: Long = 2_000, private val remindAfterMs: Long = 10 * 60_000L) {
    sealed interface Action {
        data class AutoPause(val label: String) : Action
        data class AutoResume(val label: String) : Action
        data object RemindPaused : Action
    }

    private var callMode = false
    private var silenced = false
    var autoPaused = false; private set
    var userPaused = false; private set
    private var clearSince: Long? = null
    private var pausedSince: Long? = null
    private var reminded = false

    val interrupted get() = callMode || silenced
    val paused get() = autoPaused || userPaused

    fun onMode(mode: Int, now: Long): Action? {
        callMode = mode == MODE_IN_CALL || mode == MODE_IN_COMMUNICATION || mode == MODE_RINGTONE || mode == MODE_CALL_SCREENING
        return evaluate(now)
    }

    fun onSilenced(value: Boolean, now: Long): Action? {
        silenced = value
        return evaluate(now)
    }

    fun userPause(now: Long) { userPaused = true; if (pausedSince == null) pausedSince = now }

    /** Returns false while a call still holds the microphone (resume would record silence). */
    fun userResume(now: Long): Boolean {
        if (interrupted) return false
        userPaused = false; autoPaused = false; clearSince = null; pausedSince = null; reminded = false
        return true
    }

    /** Called periodically from the recording loop. */
    fun tick(now: Long): Action? {
        if (autoPaused && !userPaused && !interrupted) {
            val since = clearSince ?: now.also { clearSince = it }
            if (now - since >= resumeDelayMs) {
                autoPaused = false; clearSince = null; pausedSince = null; reminded = false
                return Action.AutoResume("재개")
            }
        }
        val ps = pausedSince
        if (paused && ps != null && !reminded && now - ps >= remindAfterMs) { reminded = true; return Action.RemindPaused }
        return null
    }

    private fun evaluate(now: Long): Action? {
        if (interrupted) {
            clearSince = null
            if (!autoPaused && !userPaused) {
                autoPaused = true
                if (pausedSince == null) pausedSince = now
                return Action.AutoPause(if (callMode) "통화로 일시정지" else "다른 앱이 마이크를 사용해 일시정지")
            }
        } else if (autoPaused) {
            clearSince = clearSince ?: now
        }
        return null
    }

    companion object {
        // android.media.AudioManager constants (kept here so the policy is JVM-testable).
        const val MODE_NORMAL = 0
        const val MODE_RINGTONE = 1
        const val MODE_IN_CALL = 2
        const val MODE_IN_COMMUNICATION = 3
        const val MODE_CALL_SCREENING = 4

        /** §5.6: never start while a call is going on. */
        fun canStart(mode: Int) = mode == MODE_NORMAL || mode == -2 /* MODE_INVALID */ || mode == -1
    }
}
