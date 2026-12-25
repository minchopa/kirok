package io.github.stopthinkingman.kirok.report

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** The only place that knows the address. The Play source set has a [ReportSending] that does nothing, and no worker. */
object ReportSending {
    /** Without an address (every build but the GitHub release, and one for tests) the app does not even show the switch. */
    val offered: Boolean get() = BuildConfig.ENABLE_ERROR_REPORT && BuildConfig.ERROR_REPORT_URL.isNotEmpty()

    private const val TAG = "error-report"
    private const val START = "error-report-start"
    private const val SEND = "error-report-send"
    private const val AGAIN = "error-report-again"
    private const val WIFI = "error-report-wifi"

    /** Once per process, for what the last one left. */
    fun afterStart(context: Context) = enqueue<ReportSendWorker>(context, START, ExistingWorkPolicy.KEEP, ReportSender.AFTER_START_MS)

    /** After an error. KEEP: more errors do not push it away. */
    fun soon(context: Context) = enqueue<ReportSendWorker>(context, SEND, ExistingWorkPolicy.KEEP, ReportSender.PAUSE_MS)

    /** The timer ran out. */
    internal fun now(context: Context) = enqueue<ReportSendWorker>(context, SEND, ExistingWorkPolicy.KEEP, 0)

    fun cancel(context: Context) {
        WorkManager.getInstance(context).apply { cancelAllWorkByTag(TAG); cancelUniqueWork(WIFI) }
    }

    /** From inside the worker: a timer of its own, so that replacing it never stops a request. */
    internal fun again(context: Context, next: ReportSender.Next) {
        if (!offered) return
        if (next.forWifi) WorkScheduler.scheduleKick<ReportKickWorker>(context, WIFI, wifiOnly = true, minDelayMs = next.delayMs)
        else enqueue<ReportKickWorker>(context, AGAIN, ExistingWorkPolicy.REPLACE, next.delayMs)
    }

    private inline fun <reified W : ListenableWorker> enqueue(context: Context, name: String, policy: ExistingWorkPolicy, delayMs: Long) {
        if (!offered) return
        val req = OneTimeWorkRequestBuilder<W>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, req)
    }

    internal fun sender(context: Context, reports: Reports): ReportSender {
        val g = context.graph
        return ReportSender(BuildConfig.ERROR_REPORT_URL, "Kirok/" + BuildConfig.VERSION_NAME, reports, { g.reportConsent.reconcile() != null }, g.sendGate)
    }
}

/** Sends what waits. Its own failures are nobody's business: neither shown nor reported. */
class ReportSendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val reports = ErrorReporter.reports
        if (!ReportSending.offered || reports == null) return Result.success()
        try {
            ONE.withLock { ReportSending.sender(applicationContext, reports).pass() }?.let { ReportSending.again(applicationContext, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return Result.success()
    }

    private companion object {
        /** The works of a start and of an error may meet; a report goes out once. */
        val ONE = Mutex()
    }
}

/** Tiny timer worker: only wakes [ReportSendWorker]. */
class ReportKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        ReportSending.now(applicationContext)
        return Result.success()
    }
}
