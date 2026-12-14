package io.github.stopthinkingman.kirok.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.graph

/**
 * Layer 2 (15-minute safety net) and layer 3 (manual / app-open scan).
 * Records its last run so the home screen can warn when background work has stalled (>1h).
 */
class PeriodicScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        if (!manual) g.settings.markPeriodicRun()
        runCatching { g.detector.scan(auxiliarySaf = true) }

        // Resume anything interrupted (process death / reboot) or still waiting (orphaned remote uploads
        // are swept by the queue too): one KEEP wake-up of the serial queue never disturbs running work.
        val pending = g.recordings.inStates(*TranscribeQueue.RUNNABLE.toTypedArray()).any(TranscribeQueue::isRunnable)
        if (pending || g.recordings.withRemoteFile().isNotEmpty()) {
            WorkScheduler.enqueueTranscribe(applicationContext, ExistingWorkPolicy.KEEP)
        }
        WorkScheduler.enqueueSummarizePending(applicationContext)
        // Make sure the content trigger is still registered (cheap no-op if it is).
        WorkScheduler.registerMediaTrigger(applicationContext, ExistingWorkPolicy.KEEP)
        return Result.success()
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val STALL_THRESHOLD_MS = 60 * 60 * 1000L

        fun isStalled(lastRunMs: Long, onboardingDoneSinceMs: Long, nowMs: Long): Boolean {
            val reference = maxOf(lastRunMs, onboardingDoneSinceMs)
            return reference > 0 && nowMs - reference > STALL_THRESHOLD_MS
        }
    }
}
