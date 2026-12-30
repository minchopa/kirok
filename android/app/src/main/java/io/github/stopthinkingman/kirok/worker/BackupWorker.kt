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
import io.github.stopthinkingman.kirok.data.backup.BackupEncryption
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupRunner
import io.github.stopthinkingman.kirok.data.backup.DriveRestoreRules
import io.github.stopthinkingman.kirok.data.backup.PcBackup
import io.github.stopthinkingman.kirok.data.library.ReadableRunner
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.data.backup.AudioFollowUp
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.CancellationException

/**
 * Automatic PC backup (BACKUP_PLAN §6.1). Quietly does nothing unless consent + PC backup + bridge + `backup`
 * capability are all on; backs off during a restore. One run stops after [RUN_LIMIT_MS] (WorkManager's 10-minute
 * limit) and re-schedules itself; content addressing makes the next run continue where this one stopped.
 */
class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val confirmed = inputData.getBoolean(KEY_CONFIRMED, false)
        val s = g.settings.current()
        if (s.restoreInProgress || !s.pcBackupActive) return Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
        if (s.backupAudio && s.bridgeCapabilities.backupAudio) {
            try {
                setForeground(ForegroundInfo(Notifications.PROGRESS_ID, Notifications.progress(applicationContext, "PC 백업 중", "기록을 PC로 보내는 중"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
            } catch (_: Exception) {
                // Foreground start refused: continue as a normal background job.
            }
        }
        val started = System.currentTimeMillis()
        return try {
            when (val r = g.backup.backupPc(manual, confirmed, deadlineMs = started + RUN_LIMIT_MS)) {
                BackupRunner.Run.Busy -> Result.retry()
                BackupRunner.Run.Inactive, BackupRunner.Run.Restoring -> Result.success(workDataOf(KEY_RESULT to RESULT_INACTIVE))
                is BackupRunner.Run.Finished -> finish(r.outcome, manual, started)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackupException.SecretLeak) {
            // Never retried automatically: the user has to remove the key from the note first.
            Result.failure(workDataOf(KEY_RESULT to RESULT_ERROR, KEY_MESSAGE to e.message))
        } catch (e: Exception) {
            staleNotice()
            if (manual || runAttemptCount >= 5) {
                ReportCodes.backupPc(e).let { ErrorReporter.report(ReportDomain.BACKUP_PC, it.code, it.httpStatus, e) }
                Result.failure(workDataOf(KEY_RESULT to RESULT_ERROR, KEY_MESSAGE to BackupClient.messageKo(e)))
            } else Result.retry()
        }
    }

    private suspend fun finish(o: PcBackup.Outcome, manual: Boolean, started: Long): Result {
        val ctx = applicationContext
        val g = ctx.graph
        return when (o) {
            PcBackup.Outcome.Held -> {
                WorkScheduler.scheduleBackupOnWifi(ctx, g.settings.current().wifiOnly)
                Result.success(workDataOf(KEY_RESULT to RESULT_HELD))
            }
            PcBackup.Outcome.EmptyGuard -> Result.success(workDataOf(KEY_RESULT to RESULT_EMPTY))
            is PcBackup.Outcome.ShrinkConfirm ->
                Result.success(workDataOf(KEY_RESULT to RESULT_SHRINK, KEY_PREVIOUS to o.previous, KEY_CURRENT to o.current))
            is PcBackup.Outcome.Done -> {
                val readable = g.readable.run(ReadableRunner.Where.PC, manual, readableDeadline(started))
                if (o.audioPending > 0) {
                    val s = g.settings.current()
                    val wifiOnly = s.wifiOnly || s.backupAudioWifiOnly
                    val next = AudioFollowUp(o.timedOut, o.held)
                    if (next.onNetwork) WorkScheduler.scheduleBackupOnWifi(ctx, wifiOnly)
                    if (next.soon(NetworkGate.route(ctx), wifiOnly)) WorkScheduler.scheduleBackupFollowUp(ctx, 60_000)
                }
                // Edits made while this run was serializing are still marked: one more (debounced) pass.
                else if (g.backup.dirtyCount() > 0) WorkScheduler.scheduleBackupFollowUp(ctx)
                else if (readable == ReadableRunner.Outcome.LEFT) WorkScheduler.scheduleBackupFollowUp(ctx, 60_000)
                else if (readable == ReadableRunner.Outcome.HELD) WorkScheduler.scheduleBackupOnWifi(ctx, g.settings.current().wifiOnly)
                else if (readable == ReadableRunner.Outcome.FAILED) WorkScheduler.scheduleBackupFollowUp(ctx, READABLE_RETRY_MS)
                Result.success(workDataOf(KEY_RESULT to RESULT_DONE, KEY_CURRENT to o.recordings, KEY_AUDIO to o.audioUploaded, KEY_READABLE to readable.name))
            }
        }
    }

    /** §6.1 실패: one notification when no backup succeeded for 7 days (and none was shown in the last 7 days). */
    private suspend fun staleNotice() {
        val g = applicationContext.graph
        val s = g.settings.current()
        val now = System.currentTimeMillis()
        val since = maxOf(s.backupLastOkMs, 0L)
        if (since == 0L || now - since < STALE_MS || now - s.backupFailNotifiedMs < STALE_MS) return
        Notifications.backupStale(applicationContext, (now - since) / 86_400_000L)
        g.settings.markBackupFailNotified(now)
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val KEY_CONFIRMED = "confirmed"
        const val KEY_RESULT = "result"
        const val KEY_MESSAGE = "message"
        const val KEY_PREVIOUS = "previous"
        const val KEY_CURRENT = "current"
        const val KEY_AUDIO = "audio"
        const val RESULT_DONE = "done"
        const val RESULT_HELD = "held"
        const val RESULT_EMPTY = "empty"
        const val RESULT_SHRINK = "shrink"
        const val RESULT_INACTIVE = "inactive"
        const val RESULT_ERROR = "error"
        const val RUN_LIMIT_MS = 8 * 60 * 1000L
        const val KEY_READABLE = "readable"
        const val READABLE_RETRY_MS = 60 * 60 * 1000L

        /** The readable files come last, but audio that takes many runs must not keep them away: a minute is always theirs. */
        fun readableDeadline(started: Long, now: Long = System.currentTimeMillis()) = maxOf(started + RUN_LIMIT_MS, now + 60_000)
        const val STALE_MS = 7 * 86_400_000L
    }
}

/**
 * §6.5: connects restored rows to their audio. ① files already on this device (same name and size in MediaStore, and
 * the bytes hash to the row's SHA), ② audio extracted from a backup file, ③ only then downloads from the PC (unmetered
 * networks only, resumable, stops at the free-space floor). Never creates rows, never queues anything.
 */
class RestoreAudioWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = applicationContext.graph
        val s = g.settings.current()
        if (s.restoreInProgress) return Result.retry()
        val runner = g.backup
        val download = inputData.getBoolean(KEY_DOWNLOAD, false)
        val deadline = System.currentTimeMillis() + BackupWorker.RUN_LIMIT_MS
        val devicePass = runner.hasReadAudioPermission()
        var waitingForWifi = false
        val drive = DriveRestoreRules.downloadFromDrive(download, s.gdriveConnected)
        val driveKey = runCatching { BackupEncryption.folderKey(s.backupKeyStored, s.backupKey) }.getOrNull()
        val accepted = DriveRestoreRules.acceptedKeyIds(s.backupKeyStored, s.backupKey)
        var driveFiles: List<DriveFile>? = null
        var otherKeySkipped = 0
        for (p in runner.placeholders()) {
            if (System.currentTimeMillis() > deadline) {
                // REPLACE on our own name would cancel this run: continue through a delayed follow-up instead.
                WorkScheduler.enqueueRestoreAudioLater(applicationContext, download)
                return Result.success()
            }
            if (runner.relinkFromStaged(p)) continue
            if (devicePass && runCatching { runner.relinkFromDevice(p) }.getOrDefault(false)) continue
            var fromDrive = false
            var otherKey = false
            // Drive source (before the PC source): works for restore-only connected devices (gdrive_enabled off).
            if (drive) {
                if (io.github.stopthinkingman.kirok.util.NetworkGate.isMetered(applicationContext)) { waitingForWifi = true; break }
                if (applicationContext.filesDir.usableSpace < io.github.stopthinkingman.kirok.data.imports.ImportRules.MIN_FREE_BYTES + p.size) break
                val files = driveFiles ?: try {
                    runner.driveAudioFiles().also { driveFiles = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Result.retry()
                }
                val choice = DriveRestoreRules.selectAudio(files, p.sha, accepted)
                if (choice.file != null) {
                    val ok = try {
                        runner.restoreDriveAudio(choice.file, p.sha, driveKey)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return Result.retry()
                    }
                    fromDrive = ok && runner.relinkFromStaged(p)
                }
                otherKey = choice.otherKey
            }
            if (!DriveRestoreRules.asksPc(fromDrive)) continue
            if (otherKey) otherKeySkipped++
            if (!download || !s.bridgeConfigured || !s.bridgeCapabilities.backupAudio) continue
            if (io.github.stopthinkingman.kirok.util.NetworkGate.isMetered(applicationContext)) { waitingForWifi = true; break }
            if (applicationContext.filesDir.usableSpace < io.github.stopthinkingman.kirok.data.imports.ImportRules.MIN_FREE_BYTES + p.size) break
            try {
                runner.client(s).downloadAudio(p.sha, java.io.File(runner.restoreAudioDir, p.sha))
                if (runner.relinkFromStaged(p) && otherKey) otherKeySkipped--
            } catch (e: CancellationException) {
                throw e
            } catch (e: BridgeException.Api) {
                if (e.code == "not_found") continue // this snapshot never had that audio
                return Result.retry()
            } catch (e: Exception) {
                return Result.retry()
            }
        }
        if (waitingForWifi) WorkScheduler.enqueueRestoreAudioLater(applicationContext, download, unmetered = true)
        runCatching { runner.pruneRestoreAudio() }
        return if (otherKeySkipped > 0) {
            Result.success(workDataOf(KEY_OTHER_KEY_AUDIO to otherKeySkipped, KEY_MESSAGE to DriveRestoreRules.otherKeyMessage(otherKeySkipped)))
        } else Result.success()
    }

    companion object {
        const val KEY_DOWNLOAD = "download"
        const val KEY_OTHER_KEY_AUDIO = "other_key_audio"
        const val KEY_MESSAGE = "message"
    }
}
