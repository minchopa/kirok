package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.graph
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.stopthinkingman.kirok.data.budget.WifiKick
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

object WorkScheduler {
    const val MEDIA_TRIGGER = "media-trigger"
    const val PERIODIC_SCAN = "periodic-scan"
    const val SCAN_NOW = "scan-now"
    const val RECHECK_SIGNAL = "scan-recheck-signal"
    const val RECHECK_UNFINISHED = "scan-recheck-unfinished"
    private const val RECHECK_SIGNAL_DELAY_MS = 2_000L
    private const val TRIGGER_WAIT_MS = 10_000L
    const val SUMMARIZE_PENDING = "summarize-pending"
    /** Before v0.10: the retry pass itself ran under this name. Still cancelled for a restore. */
    const val SUMMARIZE_RETRY = "summarize-retry"
    /** The timer of the next summary retry; only wakes [SUMMARIZE_PENDING], so replacing it never stops a request. */
    const val SUMMARIZE_RETRY_KICK = "summarize-retry-kick"
    /** v3.1: wakes the summary queue once Wi-Fi is up (Wi-Fi only held summaries). */
    const val SUMMARIZE_WIFI_KICK = "summarize-wifi-kick"
    const val KEY_RECORDING_ID = "recording_id"
    const val KEY_MANUAL = "manual"
    const val BACKUP = "kirok_backup"
    const val BACKUP_WIFI_KICK = "kirok_backup_wifi"
    /** A separate name: a KEEP enqueue on [BACKUP] from inside the running backup would be dropped by WorkManager. */
    const val BACKUP_FOLLOWUP = "kirok_backup_followup"
    const val GDRIVE_BACKUP = "kirok_gdrive_backup"
    const val GDRIVE_FOLLOWUP = "kirok_gdrive_followup"
    const val GDRIVE_WIFI_KICK = "kirok_gdrive_wifi"
    const val RESTORE_AUDIO = "kirok_restore_audio"
    const val BACKUP_DELAY_MS = 2 * 60 * 1000L
    const val GDRIVE_BACKUP_DELAY_MS = 10 * 60 * 1000L
    const val KEY_MODEL_ID = "model_id"
    const val MODEL_DOWNLOAD_PREFIX = "stt-model-download-"
    const val SEPARATE_TAG = "diarize"
    const val MODEL_DOWNLOAD_TAG = "stt-model-download"

    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Starts layer 1 (content trigger) and layer 2 (15-minute safety net). */
    fun scheduleBackground(context: Context) {
        registerMediaTrigger(context, ExistingWorkPolicy.KEEP)
        val periodic = PeriodicWorkRequestBuilder<PeriodicScanWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_SCAN, ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    fun cancelBackground(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(MEDIA_TRIGGER)
            cancelUniqueWork(PERIODIC_SCAN)
            cancelUniqueWork(RECHECK_SIGNAL)
            cancelUniqueWork(RECHECK_UNFINISHED)
        }
    }

    /**
     * Content URI triggers fire once; the worker re-registers itself as its last step.
     * APPEND_OR_REPLACE (not REPLACE) so the re-registration never cancels the running worker.
     */
    fun registerMediaTrigger(context: Context, policy: ExistingWorkPolicy) {
        val constraints = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(60, TimeUnit.SECONDS)
            .build()
        val req = OneTimeWorkRequestBuilder<MediaTriggerWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(MEDIA_TRIGGER, policy, req)
    }

    /** One more scan once the trigger listens again ([SignalPass]), and at every start of the process (KirokApp). */
    fun recheckAfterSignal(context: Context) = recheck(context, RECHECK_SIGNAL, RECHECK_SIGNAL_DELAY_MS, afterSignal = true)

    /** One more scan for files that were not finished ([RescanBook]). */
    fun recheckUnfinished(context: Context) =
        recheck(context, RECHECK_UNFINISHED, RescanBook.DELAY_MS, afterSignal = false)

    /** Appended: the scan that asks may be this very work, and one that is running already read the list and is not cut off. */
    private fun recheck(context: Context, name: String, delayMs: Long, afterSignal: Boolean) {
        val req = OneTimeWorkRequestBuilder<RecheckWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(RecheckWorker.KEY_AFTER_SIGNAL to afterSignal))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Until the trigger is registered with the system, which happens when the run before it has ended. */
    suspend fun awaitMediaTrigger(context: Context) {
        withTimeoutOrNull(TRIGGER_WAIT_MS) {
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(MEDIA_TRIGGER)
                .first { all -> all.any { it.state == WorkInfo.State.ENQUEUED } }
        }
    }

    /** Layer 3: app open / manual "scan now". */
    fun scanNow(context: Context) {
        val req = OneTimeWorkRequestBuilder<PeriodicScanWorker>()
            .setInputData(workDataOf(PeriodicScanWorker.KEY_MANUAL to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(SCAN_NOW, ExistingWorkPolicy.KEEP, req)
    }

    /**
     * Wakes the single serial transcription queue ([TranscribeQueue.UNIQUE_NAME]); the worker picks up every
     * runnable recording itself, one at a time. APPEND_OR_REPLACE so an item queued while the worker is past
     * its last check still gets a follow-up pass (a redundant pass is a cheap no-op).
     */
    fun enqueueTranscribe(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE) {
        // No network constraint: on-device transcription must run offline. Remote uploads re-check connectivity
        // per item and arm [TranscribeQueue.CONNECTED_KICK_NAME] when offline.
        val req = OneTimeWorkRequestBuilder<TranscribeWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag("transcribe")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.UNIQUE_NAME, policy, req)
        // A run that a separation keeps going looks at once; the work above is for a run that is just ending.
        TranscribePass.poke()
    }

    /**
     * Delayed re-run for RETRYING items. A separate timer (it only re-enqueues the queue) so the backoff never
     * blocks newly queued recordings behind it.
     */
    fun scheduleTranscribeRetry(context: Context, delayMs: Long) {
        val req = OneTimeWorkRequestBuilder<TranscribeKickWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.RETRY_KICK_NAME, ExistingWorkPolicy.REPLACE, req)
    }

    /** Re-runs the queue once any network is available (remote uploads deferred while offline). */
    fun scheduleTranscribeOnConnected(context: Context) {
        val req = OneTimeWorkRequestBuilder<TranscribeKickWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.CONNECTED_KICK_NAME, ExistingWorkPolicy.KEEP, req)
    }

    /** Re-runs the queue once the device is charging (on-device charge-only setting). */
    fun scheduleTranscribeOnCharging(context: Context) {
        val req = OneTimeWorkRequestBuilder<TranscribeKickWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.CHARGE_KICK_NAME, ExistingWorkPolicy.KEEP, req)
    }

    /**
     * [WifiKick] as a WorkManager constraint. Wi-Fi/Ethernet is asked for by transport; NOT_VPN (a builder default) is
     * dropped so Tailscale on Wi-Fi counts when it reports itself unmetered. While the process lives WorkManager matches
     * every connected network, so the Wi-Fi itself meets this whatever the VPN reports, and even when it is not the route
     * ([WifiKick.fires]). Otherwise the system's JobScheduler decides, and the 15-minute pass is the safety net.
     */
    internal fun kickConstraints(need: WifiKick.Need): Constraints = when (need) {
        WifiKick.Need.UNMETERED -> Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        WifiKick.Need.WIFI -> Constraints.Builder().setRequiredNetworkRequest(
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build(),
            NetworkType.UNMETERED,
        ).build()
    }

    /** [minDelayMs]: past the current run. REPLACE: the kick only enqueues a queue, and the needed network may have changed. */
    internal inline fun <reified W : CoroutineWorker> scheduleKick(context: Context, name: String, wifiOnly: Boolean, minDelayMs: Long = 0) {
        val need = WifiKick.need(wifiOnly)
        val req = OneTimeWorkRequestBuilder<W>()
            .setConstraints(kickConstraints(need))
            .setInitialDelay(maxOf(minDelayMs, WifiKick.delayMs(need, NetworkGate.active(context), NetworkGate.connected(context))), TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, req)
    }

    /** Re-runs the queue once the held items may go: Wi-Fi ([wifiOnly]) or any unmetered network (cellular size limit). */
    fun scheduleTranscribeOnWifi(context: Context, wifiOnly: Boolean) =
        scheduleKick<TranscribeKickWorker>(context, TranscribeQueue.WIFI_KICK_NAME, wifiOnly)

    /**
     * v3.1 §1.5: same shape as [scheduleTranscribeOnWifi]. The summary worker itself never carries a Wi-Fi
     * constraint (a network change would stop it mid-request, §1.4); only this tiny kick does.
     */
    fun scheduleSummarizeOnWifi(context: Context) =
        scheduleKick<SummarizeKickWorker>(context, SUMMARIZE_WIFI_KICK, wifiOnly = true)

    /** Right after the Wi-Fi-only switch changed (or Wi-Fi came up): both queues re-decide per item. */
    fun onNetworkPolicyChanged(context: Context) {
        enqueueTranscribe(context)
        enqueueSummarizePending(context)
    }

    // ---- v0.4.0 backup (BACKUP_PLAN §6.1)

    /** Debounce rule for [enqueueBackup] (pure, JVM-tested): automatic = KEEP + 2 min, "지금 백업" = REPLACE now. */
    data class BackupSpec(val name: String, val policy: ExistingWorkPolicy, val delayMs: Long)

    fun backupSpec(manual: Boolean) =
        if (manual) BackupSpec(BACKUP, ExistingWorkPolicy.REPLACE, 0) else BackupSpec(BACKUP, ExistingWorkPolicy.KEEP, BACKUP_DELAY_MS)

    /**
     * Wakes the PC backup. KEEP (never REPLACE) for automatic triggers: a stream of edits must not push the run
     * forever. No UNMETERED constraint (Tailscale default network, §6.1); the worker gates every request itself.
     */
    fun enqueueBackup(context: Context, manual: Boolean = false, confirmed: Boolean = false) {
        val spec = backupSpec(manual)
        val req = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(!manual).build())
            .setInitialDelay(spec.delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .setInputData(workDataOf(BackupWorker.KEY_MANUAL to manual, BackupWorker.KEY_CONFIRMED to confirmed))
            .addTag("backup")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(spec.name, spec.policy, req)
    }

    /** Automatic trigger (§6.1 트리거): only when the PC backup is on; the worker re-checks everything anyway. */
    fun backupIfActive(context: Context, s: io.github.stopthinkingman.kirok.data.prefs.AppSettings) {
        if (s.pcBackupActive && !s.restoreInProgress) enqueueBackup(context)
        if (s.gdriveBackupActive && !s.restoreInProgress) enqueueDriveBackup(context)
    }

    /**
     * Called by the running backup (edits made during the run, the 8-minute continuation): a delayed kick under its own
     * name that enqueues [BACKUP] after this run has finished.
     */
    fun scheduleBackupFollowUp(context: Context, delayMs: Long = BACKUP_DELAY_MS) {
        val req = OneTimeWorkRequestBuilder<BackupKickWorker>().setInitialDelay(delayMs, TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(BACKUP_FOLLOWUP, ExistingWorkPolicy.REPLACE, req)
    }

    /** Held by the network gate: one more automatic run once the needed network is up (delayed past the current run). */
    fun scheduleBackupOnWifi(context: Context, wifiOnly: Boolean) =
        scheduleKick<BackupKickWorker>(context, BACKUP_WIFI_KICK, wifiOnly, minDelayMs = 60_000)

    fun enqueueRestoreAudio(context: Context, download: Boolean, unmetered: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<RestoreAudioWorker>()
            .setConstraints(if (unmetered) Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build() else connected)
            .setInputData(workDataOf(RestoreAudioWorker.KEY_DOWNLOAD to download))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(RESTORE_AUDIO, ExistingWorkPolicy.REPLACE, req)
    }

    /** Continuation of [RestoreAudioWorker] from inside itself (a separate name, so the running pass is not replaced). */
    fun enqueueRestoreAudioLater(context: Context, download: Boolean, unmetered: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<RestoreAudioWorker>()
            .setConstraints(if (unmetered) Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build() else connected)
            .setInputData(workDataOf(RestoreAudioWorker.KEY_DOWNLOAD to download))
            .setInitialDelay(1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(RESTORE_AUDIO + "_next", ExistingWorkPolicy.REPLACE, req)
    }

    // ---- v0.14.0 PC web library

    const val LIBRARY_SYNC = "kirok_library_sync"
    const val LIBRARY_DELAY_MS = 30_000L

    /** KEEP: changes that come one after another are one round. */
    fun enqueueLibrarySync(context: Context, delayMs: Long = 0, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val req = OneTimeWorkRequestBuilder<LibrarySyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(LIBRARY_SYNC, policy, req)
    }

    fun cancelLibrarySync(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(LIBRARY_SYNC)

    // ---- v0.6.0 Google Drive backup (GDRIVE_BACKUP_PLAN §4.3)

    /** Debounce rule for [enqueueDriveBackup]: automatic = KEEP + 10 min, "지금 백업" = REPLACE now. */
    data class DriveBackupSpec(val name: String, val policy: ExistingWorkPolicy, val delayMs: Long)

    fun gdriveBackupSpec(manual: Boolean) =
        if (manual) DriveBackupSpec(GDRIVE_BACKUP, ExistingWorkPolicy.REPLACE, 0L)
        else DriveBackupSpec(GDRIVE_BACKUP, ExistingWorkPolicy.KEEP, GDRIVE_BACKUP_DELAY_MS)

    /** No UNMETERED constraint (the worker gates the upload itself with UploadPolicy, §4.3). */
    fun enqueueDriveBackup(context: Context, manual: Boolean = false, confirmed: Boolean = false) {
        val spec = gdriveBackupSpec(manual)
        val req = OneTimeWorkRequestBuilder<DriveBackupWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(!manual).build())
            .setInitialDelay(spec.delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .setInputData(workDataOf(DriveBackupWorker.KEY_MANUAL to manual, DriveBackupWorker.KEY_CONFIRMED to confirmed))
            .addTag("gdrive-backup")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(spec.name, spec.policy, req)
    }

    /** Disconnected: the run that is on its way stops too. */
    fun cancelDriveBackup(context: Context) =
        WorkManager.getInstance(context).run { listOf(GDRIVE_BACKUP, GDRIVE_FOLLOWUP, GDRIVE_WIFI_KICK).forEach { cancelUniqueWork(it) } }

    /** Edits made during a run / the 8-minute continuation: a separate name so the running worker is not replaced. */
    fun scheduleDriveFollowUp(context: Context, delayMs: Long = GDRIVE_BACKUP_DELAY_MS) {
        val req = OneTimeWorkRequestBuilder<DriveBackupKickWorker>().setInitialDelay(delayMs, TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(GDRIVE_FOLLOWUP, ExistingWorkPolicy.REPLACE, req)
    }

    /** Held by the network gate: one more automatic run once the needed network is up. */
    fun scheduleDriveOnWifi(context: Context, wifiOnly: Boolean) =
        scheduleKick<DriveBackupKickWorker>(context, GDRIVE_WIFI_KICK, wifiOnly, minDelayMs = 60_000)

    /** On-device transcription model install (supports + model, SHA-256 verified, safely extracted). */
    fun enqueueModelDownload(context: Context, id: String) {
        val req = OneTimeWorkRequestBuilder<io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelDownloadWorker>()
            .setInputData(workDataOf(KEY_MODEL_ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(MODEL_DOWNLOAD_TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(MODEL_DOWNLOAD_PREFIX + id, ExistingWorkPolicy.KEEP, req)
    }

    fun cancelModelDownload(context: Context, id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(MODEL_DOWNLOAD_PREFIX + id)
    }

    // ---- v0.11.0 speaker separation of stored transcripts

    /** Behind a running work of the same recording: a new transcript or press must not be lost with it. */
    fun enqueueSeparate(context: Context, recordingId: Long) {
        val req = OneTimeWorkRequestBuilder<DiarizeWorker>().addTag(SEPARATE_TAG).build()
        WorkManager.getInstance(context).enqueueUniqueWork("diarize-$recordingId", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    fun scheduleSeparateOnCharging(context: Context) {
        val req = OneTimeWorkRequestBuilder<DiarizeKickWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .addTag(SEPARATE_TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("diarize-charge-kick", ExistingWorkPolicy.REPLACE, req)
    }

    fun resendToPc(context: Context, recordingId: Long) {
        val req = OneTimeWorkRequestBuilder<PcResendWorker>()
            .setConstraints(connected)
            .setInputData(workDataOf(KEY_RECORDING_ID to recordingId))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("pc-resend-$recordingId", ExistingWorkPolicy.REPLACE, req)
    }

    /** Unique works cancelled while a restore writes the DB (§6.4 ①), plus the Drive ones (§4.3). */
    val RESTORE_CANCEL_WORKS = listOf(
        TranscribeQueue.UNIQUE_NAME, SUMMARIZE_PENDING, SUMMARIZE_RETRY, SUMMARIZE_RETRY_KICK, SCAN_NOW, RECHECK_SIGNAL, RECHECK_UNFINISHED, BACKUP, BACKUP_FOLLOWUP,
        GDRIVE_BACKUP, GDRIVE_FOLLOWUP, LIBRARY_SYNC,
    )

    /** §6.4 ①: nothing transcribes, summarizes, scans or backs up while a restore writes the DB. */
    fun pauseForRestore(context: Context) {
        WorkManager.getInstance(context).apply {
            RESTORE_CANCEL_WORKS.forEach { cancelUniqueWork(it) }
            cancelAllWorkByTag("summarize")
            cancelAllWorkByTag(SEPARATE_TAG)
        }
    }

    /** §6.4 ⑥: background detection again (only after onboarding, as at app start). */
    fun resumeAfterRestore(context: Context, background: Boolean) {
        if (background) scheduleBackground(context)
    }

    /** [manual]: the user asked for this recording now; it does not wait for the retry time (SummaryPass). */
    fun enqueueSummarize(context: Context, recordingId: Long, manual: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>()
            .setConstraints(connected)
            .setInputData(workDataOf(KEY_RECORDING_ID to recordingId, KEY_MANUAL to manual))
            .addTag("summarize")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("summarize-$recordingId", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Retry every SUMMARY_PENDING item (network change, 15-minute tick, app open, manual button). */
    fun enqueueSummarizePending(context: Context) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>().setConstraints(connected).build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_PENDING, ExistingWorkPolicy.KEEP, req)
    }

    /** A kick fired: one more pass after a running one, whose list may be older than the newest recording. */
    fun appendSummarizePending(context: Context) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>().setConstraints(connected).build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_PENDING, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Next retry of all pending summaries (the newest time wins); waits for connectivity as well. */
    fun scheduleSummaryRetry(context: Context, delayMs: Long) {
        val req = OneTimeWorkRequestBuilder<SummarizeKickWorker>()
            .setConstraints(connected)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_RETRY_KICK, ExistingWorkPolicy.REPLACE, req)
    }
}

/** Tiny timer worker: only wakes the serial transcription queue (never transcribes itself). */
class TranscribeKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        WorkScheduler.enqueueTranscribe(applicationContext)
        return Result.success()
    }
}

/** Tiny kick worker: only wakes the pending-summary pass (never summarizes itself). */
class SummarizeKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        WorkScheduler.appendSummarizePending(applicationContext)
        return Result.success()
    }
}

/** Tiny kick worker: wakes the automatic backup once Wi-Fi is up (never backs up itself). */
class BackupKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        WorkScheduler.enqueueBackup(applicationContext)
        return Result.success()
    }
}

/** One round with the web library while the app is not on the screen; the next one comes with the 15-minute pass. */
class LibrarySyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val r = applicationContext.graph.library.sync(System.currentTimeMillis() + BackupWorker.RUN_LIMIT_MS)
        // The first round may be long, and the web may have changed something while this one ran.
        if (r == io.github.stopthinkingman.kirok.data.library.LibraryRunner.Outcome.LEFT)
            WorkScheduler.enqueueLibrarySync(applicationContext, WorkScheduler.LIBRARY_DELAY_MS, policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}

/** Tiny kick worker: wakes the Google Drive backup (never backs up itself). */
class DriveBackupKickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        WorkScheduler.enqueueDriveBackup(applicationContext)
        return Result.success()
    }
}
