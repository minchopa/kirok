package io.github.stopthinkingman.kirok.worker

import android.content.Context
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

object WorkScheduler {
    const val MEDIA_TRIGGER = "media-trigger"
    const val PERIODIC_SCAN = "periodic-scan"
    const val SCAN_NOW = "scan-now"
    const val SUMMARIZE_PENDING = "summarize-pending"
    const val SUMMARIZE_RETRY = "summarize-retry"
    /** v3.1: wakes the summary queue once an unmetered network is up (Wi-Fi only held summaries). */
    const val SUMMARIZE_WIFI_KICK = "summarize-wifi-kick"
    const val KEY_RECORDING_ID = "recording_id"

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
        val req = OneTimeWorkRequestBuilder<TranscribeWorker>()
            .setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag("transcribe")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.UNIQUE_NAME, policy, req)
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

    /** Re-runs the queue once an unmetered network is available (large files held back on cellular). */
    fun scheduleTranscribeOnUnmetered(context: Context) {
        val req = OneTimeWorkRequestBuilder<TranscribeKickWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscribeQueue.WIFI_KICK_NAME, ExistingWorkPolicy.KEEP, req)
    }

    /**
     * v3.1 §1.5: same shape as [scheduleTranscribeOnUnmetered]. The summary worker itself never carries an UNMETERED
     * constraint (a network change would stop it mid-request, §1.4); only this tiny kick does.
     */
    fun scheduleSummarizeOnUnmetered(context: Context) {
        val req = OneTimeWorkRequestBuilder<SummarizeKickWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_WIFI_KICK, ExistingWorkPolicy.KEEP, req)
    }

    /** Right after the Wi-Fi-only switch changed (or Wi-Fi came up): both queues re-decide per item. */
    fun onNetworkPolicyChanged(context: Context) {
        enqueueTranscribe(context)
        enqueueSummarizePending(context)
    }

    fun enqueueSummarize(context: Context, recordingId: Long) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>()
            .setConstraints(connected)
            .setInputData(workDataOf(KEY_RECORDING_ID to recordingId))
            .addTag("summarize")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("summarize-$recordingId", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Retry every SUMMARY_PENDING item (network change, 15-minute tick, app open, manual button). */
    fun enqueueSummarizePending(context: Context) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>().setConstraints(connected).build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_PENDING, ExistingWorkPolicy.KEEP, req)
    }

    /** Delayed retry after the bridge was unreachable; waits for connectivity as well. */
    fun scheduleSummaryRetry(context: Context, delayMinutes: Long = 5) {
        val req = OneTimeWorkRequestBuilder<SummarizeWorker>()
            .setConstraints(connected)
            .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(SUMMARIZE_RETRY, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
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
        WorkScheduler.enqueueSummarizePending(applicationContext)
        return Result.success()
    }
}
