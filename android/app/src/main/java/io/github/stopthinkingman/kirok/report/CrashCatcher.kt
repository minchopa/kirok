package io.github.stopthinkingman.kirok.report

/** Keeps a report of an uncaught exception, then lets the app crash as it would have. */
class CrashCatcher(private val reports: Reports, private val next: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        try {
            reports.crash(e)
        } catch (_: Throwable) {
            // Nothing may stand between a crash and the system's own handling of it.
        } finally {
            next?.uncaughtException(t, e)
        }
    }

    companion object {
        fun install(reports: Reports) = Thread.setDefaultUncaughtExceptionHandler(CrashCatcher(reports, Thread.getDefaultUncaughtExceptionHandler()))
    }
}
