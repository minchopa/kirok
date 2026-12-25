package io.github.stopthinkingman.kirok.report

import android.app.ActivityManager
import android.content.Context

/** The system's record of how a process ended; only the numbers of ApplicationExitInfo, never its description or trace. */
data class ExitRecord(val pid: Int, val reason: Int, val status: Int, val timeMs: Long)

/** An end worth reporting. */
data class ProcessEnd(val anr: Boolean, val stage: ReportStage, val reason: Int, val status: Int, val timeMs: Long)

/** How the previous run ended, when neither the app nor its crash handler could say so. */
class ExitInfoReader(private val record: (pid: Int) -> ExitRecord?) {
    /** [consentAtMs]: what happened before the user agreed is not looked at. */
    fun read(previous: PreviousRun?, versionCode: Int, consentAtMs: Long): ProcessEnd? {
        // Without a signed-in run a crash before onCreate would pass for a native one; of another version, it is not this one's.
        if (previous == null || previous.run.versionCode != versionCode) return null
        val r = record(previous.run.pid)?.takeIf { it.pid == previous.run.pid } ?: return null
        if (r.timeMs <= previous.run.startMs || r.timeMs <= consentAtMs) return null
        val anr = when (r.reason) {
            REASON_CRASH_NATIVE -> false
            // About half of all native crashes are recorded as Java ones. Of a real one the crash handler left its mark.
            REASON_CRASH -> if (previous.caughtPid == r.pid) return null else false
            REASON_ANR -> true
            else -> return null
        }
        return ProcessEnd(anr, previous.stage, r.reason, r.status, r.timeMs)
    }

    companion object {
        // ApplicationExitInfo.REASON_*
        const val REASON_CRASH = 4
        const val REASON_CRASH_NATIVE = 5
        const val REASON_ANR = 6

        fun of(context: Context) = ExitInfoReader { pid ->
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, pid, 1)?.firstOrNull()
                ?.let { ExitRecord(it.pid, it.reason, it.status, it.timestamp) }
        }
    }
}
