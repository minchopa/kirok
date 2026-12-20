package io.github.stopthinkingman.kirok.util

import android.util.Log
import io.github.stopthinkingman.kirok.BuildConfig

/** Phase markers read by scripts/perf-run.sh. Only the perf build type logs; elsewhere R8 drops the calls. */
object PerfLog {
    fun mark(event: String, detail: String = "") {
        if (!BuildConfig.PERF_LOG) return
        Log.i("KirokPerf", "PERF|$event|t=${android.os.SystemClock.elapsedRealtime()}|$detail")
    }

    /** Short content hash, to check that an optimization leaves the transcript unchanged. */
    fun sha(text: String): String {
        if (!BuildConfig.PERF_LOG) return ""
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return d.take(8).joinToString("") { "%02x".format(it) }
    }
}
