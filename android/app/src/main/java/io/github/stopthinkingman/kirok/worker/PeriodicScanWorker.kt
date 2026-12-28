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
        // §6.4 ①: a restore is writing the DB (it re-arms background work when it ends).
        if (g.settings.current().restoreInProgress) return Result.success()
        if (!manual) g.settings.markPeriodicRun()
        // Before the scan: what appears while it runs is then heard by the trigger (no-op when it is registered).
        WorkScheduler.registerMediaTrigger(applicationContext, ExistingWorkPolicy.KEEP)
        runCatching { g.detector.scan(if (manual) ScanVia.APP_OPEN else ScanVia.PERIODIC, auxiliarySaf = true) }

        // Resume anything interrupted (process death / reboot) or still waiting (orphaned remote uploads
        // are swept by the queue too): one KEEP wake-up of the serial queue never disturbs running work.
        val pending = g.recordings.inStates(*TranscribeQueue.RUNNABLE.toTypedArray()).any(TranscribeQueue::isRunnable)
        if (pending || g.recordings.withRemoteFile().isNotEmpty()) {
            WorkScheduler.enqueueTranscribe(applicationContext, ExistingWorkPolicy.KEEP)
        }
        runCatching { g.separation.resumeQueue() }
        runCatching { g.separation.summaries.releaseDue() }
        WorkScheduler.enqueueSummarizePending(applicationContext)
        // §6.1: pending edits (notes, tags, highlights) reach the PC within ~30 minutes even without other triggers.
        runCatching {
            val s = g.settings.current()
            if (s.pcBackupActive && System.currentTimeMillis() - s.backupLastTryMs > BACKUP_IDLE_MS && g.backup.dirtyCount() > 0) {
                WorkScheduler.enqueueBackup(applicationContext)
            }
            if (s.gdriveBackupActive && System.currentTimeMillis() - s.gdriveLastTryMs > BACKUP_IDLE_MS && g.backup.driveDirty(s)) {
                WorkScheduler.enqueueDriveBackup(applicationContext)
            }
        }
        runCatching { g.deletes.purgeExpired() }
        runCatching { if (g.settings.current().webLibraryActive) WorkScheduler.enqueueLibrarySync(applicationContext) }
        return Result.success()
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val STALL_THRESHOLD_MS = 60 * 60 * 1000L
        const val BACKUP_IDLE_MS = 30 * 60 * 1000L

        fun isStalled(lastRunMs: Long, onboardingDoneSinceMs: Long, nowMs: Long): Boolean {
            val reference = maxOf(lastRunMs, onboardingDoneSinceMs)
            return reference > 0 && nowMs - reference > STALL_THRESHOLD_MS
        }
    }
}
