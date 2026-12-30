package io.github.stopthinkingman.kirok.recorder

/**
 * Holds a wake lock for as long as a recording goes on. The lock has a timeout, so that a lost release cannot keep the
 * phone awake for good, and is therefore taken again from the recording loop: a recording may be longer than it.
 * [acquire] of a lock that is not reference counted starts its timeout anew.
 */
internal class WakeKeeper(
    private val acquire: (timeoutMs: Long) -> Unit,
    private val release: () -> Unit,
    private val now: () -> Long,
) {
    private var takenAt = 0L
    private var held = false

    @Synchronized
    fun start() {
        held = true
        take()
    }

    /** Often, from any thread. Nothing after [stop]. */
    @Synchronized
    fun keep() {
        if (held && now() - takenAt >= RENEW_MS) take()
    }

    @Synchronized
    fun stop() {
        if (!held) return
        held = false
        release()
    }

    private fun take() {
        takenAt = now()
        acquire(TIMEOUT_MS)
    }

    companion object {
        const val TIMEOUT_MS = 6 * 60 * 60 * 1000L
        const val RENEW_MS = 10 * 60 * 1000L
    }
}
