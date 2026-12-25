package io.github.stopthinkingman.kirok.report

import android.content.Context
import android.os.Build
import android.os.Process
import io.github.stopthinkingman.kirok.BuildConfig
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The one way in for the rest of the app. Where a failure is final for the user, it is named here by a [ReportCode]; what
 * becomes of it is decided by [ReportPolicy]. Does nothing while reports are off, and never throws.
 */
object ErrorReporter {
    /** Null where the feature does not exist (Play edition), and until [install]. */
    @Volatile var reports: Reports? = null
        internal set
    /** Files are not written on the caller's thread, which may be the main one. */
    internal var executor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "error-reports").apply { isDaemon = true } }

    /** First thing in the process. Returns what the previous run left. */
    fun install(context: Context): PreviousRun? = try {
        val abi = ReportBuilder.abi(Build.SUPPORTED_ABIS.firstOrNull())
        if (!BuildConfig.ENABLE_ERROR_REPORT || abi == null) null else {
            val app = ReportApp(
                VersionName(BuildConfig.VERSION_NAME.substringBefore('-')), BuildConfig.VERSION_CODE,
                if (BuildConfig.FLAVOR == ReportFlavor.PLAY.wire) ReportFlavor.PLAY else ReportFlavor.GITHUB, BuildId(BuildConfig.GIT_SHA),
            )
            val device = ReportDevice(Build.VERSION.SDK_INT, abi, ReportBuilder.maker(Build.MANUFACTURER), ReportBuilder.model(Build.MODEL))
            val run = ProcessRun(Process.myPid(), System.currentTimeMillis(), BuildConfig.VERSION_CODE)
            val r = Reports(File(context.noBackupFilesDir, "reports"), ReportBuilder(app, device), run)
            val previous = r.start()
            CrashCatcher.install(r)
            reports = r
            previous
        }
    } catch (_: Exception) {
        null
    }

    fun report(domain: ReportDomain, code: ReportCode, httpStatus: Int? = null, throwable: Throwable? = null, engineModel: ReportModel? = null) =
        later { it.error(domain, code, httpStatus, throwable, engineModel) }

    /** A failure that is retried without end; [id] and [part] only tell one piece of work from another on this phone. */
    fun reportRepeated(part: Repeating, id: Long, domain: ReportDomain, code: ReportCode, httpStatus: Int?, throwable: Throwable) =
        later { it.repeated("${part.name}$id", domain, code, httpStatus, throwable) }

    fun settled(part: Repeating, id: Long) = later { it.settled("${part.name}$id") }

    enum class Repeating { RECORDING, SUMMARY }

    inline fun <T> during(stage: ReportStage, block: () -> T): T {
        val end = begin(stage)
        try { return block() } finally { end() }
    }

    fun begin(stage: ReportStage): () -> Unit = runCatching { reports?.begin(stage) }.getOrNull()?.let { end -> { runCatching { end() }; Unit } } ?: {}

    private inline fun later(crossinline block: (Reports) -> Unit) {
        val r = reports ?: return
        val seen = r.session ?: return
        runCatching { executor.execute { runCatching { r.within(seen) { block(r) } } } }
    }
}
