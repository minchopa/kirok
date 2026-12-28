package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.network.ReportCodes
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportDomain
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.library.ReadableRunner
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.gdrive.DriveErrors
import io.github.stopthinkingman.kirok.data.backup.AudioFollowUp
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.CancellationException

/** Pure rules of the Drive worker (JVM-tested). */
object DriveBackupPolicy {
    const val MIN_AUTO_INTERVAL_MS = 60 * 60 * 1000L

    /**
     * §4.3 자동 실행 최소 간격 1시간 (`gdrive_last_ok_ms` 기준). Manual runs are unrestricted; when text is not dirty
     * (only audio is left) the interval is not applied.
     */
    fun autoAllowed(manual: Boolean, lastOkMs: Long, nowMs: Long, dirty: Boolean): Boolean =
        manual || lastOkMs <= 0L || nowMs - lastOkMs >= MIN_AUTO_INTERVAL_MS || !dirty
}

/**
 * Google Drive backup worker (GDRIVE_BACKUP_PLAN §4.3). Own unique work `kirok_gdrive_backup`, shares
 * [io.github.stopthinkingman.kirok.data.backup.BackupRunner.LOCK] only while writing the archive, stops at 8 minutes
 * and re-schedules a separate follow-up. Foreground service only during the audio stage (refusal is ignored).
 */
class DriveBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val confirmed = inputData.getBoolean(KEY_CONFIRMED, false)
        val s = g.settings.current()
        if (s.restoreInProgress) return Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
        if (!s.gdriveConnected || (!manual && !s.gdriveBackupActive)) return Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
        val dirty = g.backup.driveDirty(s)
        if (!DriveBackupPolicy.autoAllowed(manual, s.gdriveLastOkMs, System.currentTimeMillis(), dirty)) {
            return Result.success(workDataOf(KEY_RESULT to RESULT_SKIPPED))
        }
        val wasNeedsReconnect = s.gdriveNeedsReconnect
        val started = System.currentTimeMillis()
        g.backup.onDriveAudioStage = {
            try {
                setForeground(
                    ForegroundInfo(
                        Notifications.PROGRESS_ID,
                        Notifications.progress(applicationContext, "Google Drive 백업 중", "원본 오디오를 올리는 중"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    ),
                )
            } catch (_: Exception) {
                // Foreground start refused: continue as a normal background job.
            }
        }
        return try {
            when (val r = g.backup.backupDrive(manual, confirmed, deadlineMs = started + RUN_LIMIT_MS)) {
                DriveBackup.Outcome.Busy -> Result.retry()
                DriveBackup.Outcome.Inactive, DriveBackup.Outcome.Restoring ->
                    Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
                is DriveBackup.Outcome.Unavailable -> {
                    ErrorReporter.report(ReportDomain.BACKUP_DRIVE, ReportCodes.driveAuth(r.reason))
                    // Manual runs surface the Play services status code; automatic runs stay quiet.
                    if (manual) Result.success(workDataOf(KEY_RESULT to RESULT_UNAVAILABLE, KEY_REASON to r.reason))
                    else Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
                }
                is DriveBackup.Outcome.Done -> finish(r, started, manual)
                DriveBackup.Outcome.Held -> {
                    WorkScheduler.scheduleDriveOnWifi(applicationContext, g.settings.current().wifiOnly)
                    Result.success(workDataOf(KEY_RESULT to RESULT_HELD))
                }
                DriveBackup.Outcome.EmptyGuard -> Result.success(workDataOf(KEY_RESULT to RESULT_EMPTY))
                DriveBackup.Outcome.NeedsPassword -> Result.success(workDataOf(KEY_RESULT to RESULT_NEEDS_PASSWORD))
                DriveBackup.Outcome.NeedsReconnect -> {
                    if (!wasNeedsReconnect) Notifications.gdriveReconnect(applicationContext)
                    Result.success(workDataOf(KEY_RESULT to RESULT_NEEDS_RECONNECT))
                }
                DriveBackup.Outcome.QuotaFull -> {
                    quotaNotice()
                    Result.success(workDataOf(KEY_RESULT to RESULT_QUOTA))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackupException.SecretLeak) {
            Result.failure(workDataOf(KEY_RESULT to RESULT_ERROR, KEY_MESSAGE to e.message))
        } catch (e: Exception) {
            staleNotice()
            if (manual || runAttemptCount >= 5) {
                ReportCodes.backupDrive(e).let { ErrorReporter.report(ReportDomain.BACKUP_DRIVE, it.code, it.httpStatus, e) }
                Result.failure(workDataOf(KEY_RESULT to RESULT_ERROR, KEY_MESSAGE to DriveErrors.messageKo(e)))
            } else {
                Result.retry()
            }
        } finally {
            g.backup.onDriveAudioStage = null
        }
    }

    private suspend fun finish(o: DriveBackup.Outcome.Done, started: Long, manual: Boolean): Result {
        val ctx = applicationContext
        val g = ctx.graph
        val now = System.currentTimeMillis()
        val readable = g.readable.run(ReadableRunner.Where.DRIVE, manual, BackupWorker.readableDeadline(started))
        if (o.audioPending > 0) {
            val wifiOnly = g.settings.current().wifiOnly
            WorkScheduler.scheduleDriveOnWifi(ctx, wifiOnly)
            // Audio left over is either cut off by the time limit or waiting for the network.
            if (AudioFollowUp(o.timedOut, held = !o.timedOut).soon(NetworkGate.route(ctx), wifiOnly)) WorkScheduler.scheduleDriveFollowUp(ctx, 60_000)
        } else if (g.backup.gdriveHasPendingWork() || g.backup.driveDirty(g.settings.current()) || now - started >= RUN_LIMIT_MS - 2_000) {
            WorkScheduler.scheduleDriveFollowUp(ctx, 60_000)
        } else when (readable) {
            ReadableRunner.Outcome.LEFT -> WorkScheduler.scheduleDriveFollowUp(ctx, 60_000)
            ReadableRunner.Outcome.HELD -> WorkScheduler.scheduleDriveOnWifi(ctx, g.settings.current().wifiOnly)
            ReadableRunner.Outcome.FAILED -> WorkScheduler.scheduleDriveFollowUp(ctx, BackupWorker.READABLE_RETRY_MS)
            else -> Unit
        }
        return Result.success(
            workDataOf(
                KEY_RESULT to RESULT_DONE,
                KEY_CURRENT to o.recordings,
                KEY_AUDIO to o.audioUploaded,
                KEY_ARCHIVE to o.archiveUploaded,
                BackupWorker.KEY_READABLE to readable.name,
            ),
        )
    }

    /** §4.3: 7 days without a successful backup → one notification (`gdrive_fail_notified_ms`). */
    private suspend fun staleNotice() {
        val g = applicationContext.graph
        val s = g.settings.current()
        val now = System.currentTimeMillis()
        val since = s.gdriveLastOkMs
        if (since <= 0L || now - since < STALE_MS || now - s.gdriveFailNotifiedMs < STALE_MS) return
        Notifications.gdriveStale(applicationContext, (now - since) / 86_400_000L)
        g.settings.markGdriveFailNotified(now)
    }

    /** QuotaFull: notify at once, deduplicated so consecutive triggers do not repeat it. */
    private suspend fun quotaNotice() {
        val g = applicationContext.graph
        val s = g.settings.current()
        val now = System.currentTimeMillis()
        if (now - s.gdriveFailNotifiedMs < QUOTA_NOTICE_MS) return
        Notifications.gdriveQuotaFull(applicationContext)
        g.settings.markGdriveFailNotified(now)
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val KEY_CONFIRMED = "confirmed"
        const val KEY_RESULT = "result"
        const val KEY_MESSAGE = "message"
        const val KEY_REASON = "reason"
        const val KEY_CURRENT = "current"
        const val KEY_AUDIO = "audio"
        const val KEY_ARCHIVE = "archive"
        const val RESULT_DONE = "done"
        const val RESULT_HELD = "held"
        const val RESULT_EMPTY = "empty"
        const val RESULT_SKIPPED = "skipped"
        const val RESULT_INACTIVE = "inactive"
        const val RESULT_UNAVAILABLE = "unavailable"
        const val RESULT_NEEDS_PASSWORD = "needs_password"
        const val RESULT_NEEDS_RECONNECT = "needs_reconnect"
        const val RESULT_QUOTA = "quota"
        const val RESULT_ERROR = "error"
        const val RUN_LIMIT_MS = 8 * 60 * 1000L
        const val STALE_MS = 7 * 86_400_000L
        const val QUOTA_NOTICE_MS = 24 * 60 * 60 * 1000L
    }
}
