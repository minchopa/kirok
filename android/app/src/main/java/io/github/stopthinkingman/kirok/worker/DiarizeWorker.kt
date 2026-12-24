package io.github.stopthinkingman.kirok.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.data.summaries.PcResend
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BridgeException

/**
 * Speaker separation of a stored transcript (unique `diarize-<id>`). It works through every queued job, so a job added
 * meanwhile finds nothing left to do in its own work.
 */
class DiarizeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        applicationContext.graph.separation.drain(this) { title, name ->
            try {
                setForeground(ForegroundInfo(Notifications.SEPARATE_ID, Notifications.progress(applicationContext, title, name), Notifications.serviceType(media = true, data = false)))
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
        return Result.success()
    }
}

/** The charger was connected: jobs waiting for it are queued again. */
class DiarizeKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        applicationContext.graph.separation.charging()
        return Result.success()
    }
}

/** A summary has waited long enough for its speakers ([io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs.dueHolds]). */
class SummaryReleaseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        // The end of the restore looks at every hold again.
        if (!g.settings.current().restoreInProgress) g.separation.summaries.releaseDue()
        return Result.success()
    }
}

/** The PC has saved this recording without its speakers: the stored summary is delivered once more ([PcResend]). */
class PcResendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val id = inputData.getLong(WorkScheduler.KEY_RECORDING_ID, -1)
        if (g.settings.current().restoreInProgress || !PcResend.due(g, id)) return Result.success()
        return try {
            io.github.stopthinkingman.kirok.data.summaries.SummaryDelivery.deliverOne(g, id)
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val later = e is BridgeException.WifiOnlyHold || e is BridgeException.Offline || (e is BridgeException.Api && e.retryAfterSec != null)
            if (later && runAttemptCount < MAX_TRIES) Result.retry() else Result.success()
        }
    }

    private companion object { const val MAX_TRIES = 10 }
}
