package io.github.stopthinkingman.kirok.util

/**
 * True at most once per [everyMs], and not before [everyMs] after it was made: whoever makes it has just done the work.
 */
class Throttle(private val everyMs: Long, private val now: () -> Long) {
    private var last = now()

    @Synchronized
    fun due(): Boolean {
        val t = now()
        if (t - last < everyMs) return false
        last = t
        return true
    }
}
