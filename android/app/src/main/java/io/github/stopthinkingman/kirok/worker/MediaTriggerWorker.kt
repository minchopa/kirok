package io.github.stopthinkingman.kirok.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.graph

/** Layer 1: woken by WorkManager when MediaStore audio changes, even if the app process was dead. */
class MediaTriggerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            applicationContext.graph.detector.scan()
        } catch (_: Exception) {
            // Periodic scan is the safety net.
        } finally {
            // Triggers are one-shot: re-register as the very last step (appended, so this run isn't cancelled).
            WorkScheduler.registerMediaTrigger(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        return Result.success()
    }
}
