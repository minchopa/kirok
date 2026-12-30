package io.github.stopthinkingman.kirok

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import io.github.stopthinkingman.kirok.data.export.ExportFiles
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ExitInfoReader
import io.github.stopthinkingman.kirok.report.PreviousRun
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportDomain
import io.github.stopthinkingman.kirok.report.ReportSending
import io.github.stopthinkingman.kirok.worker.Notifications
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

class KirokApp : Application() {
    lateinit var graph: AppGraph
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The trash is emptied at the start of the process; one that lives on does it again when the app is opened. */
    val trashSweep = io.github.stopthinkingman.kirok.util.Throttle(24 * 60 * 60 * 1000L, android.os.SystemClock::elapsedRealtime)

    /** A restore was cut off before its commit (process death): the backup screen says so once. */
    @Volatile var restoreInterrupted: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // Before anything that can crash.
        val previousRun = ErrorReporter.install(this)
        graph = AppGraph(this)
        ErrorReporter.reports?.onError = { ReportSending.soon(this) }
        graph.settings.onConsentWithdrawn = { save -> graph.reportConsent.disable(save) }
        appScope.launch(Dispatchers.IO) { runCatching { checkErrorReports(previousRun) } }
        Notifications.createChannels(this)
        // A restorable setting changed (DataStore): global backup mark, so the next PC backup carries it (§2.5).
        graph.settings.onRestorableChanged = {
            runCatching { io.github.stopthinkingman.kirok.data.backup.BackupTables.markGlobal(io.github.stopthinkingman.kirok.data.backup.RoomBackupSql(graph.db)) }
        }
        appScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { io.github.stopthinkingman.kirok.network.stt.UploadTemp(cacheDir).sweep() } }
        appScope.launch {
            // §6.4 중단 복구: before anything else touches the DB or the attachments directory.
            restoreInterrupted = runCatching { graph.backup.recoverOnStart() }.getOrDefault(false)
            reportDatabase()
            // At the start and whenever one of the switches changes, wherever that was.
            appScope.launch {
                graph.settings.settings.distinctUntilChangedBy { it.gdriveCopyRules }.collect { runCatching { graph.backup.tidyDrive() } }
            }
            // Fingerprints left although the switch is off. After the recovery: a cut-off restore still blocks it.
            graph.voiceLearner.eraseLeftoversInBackground()
            // v0.11.0: the voice model moves to the model store it now shares with speaker separation; no second download.
            runCatching { io.github.stopthinkingman.kirok.voice.VoiceModels.candidates.forEach { graph.voiceModels.prepare(it) } }
            // Names saved before the voice model was there, when the process ended before they were learned.
            graph.voiceLearner.learnPendingInBackground()
            val firstInstall = runCatching { packageManager.getPackageInfo(packageName, 0).firstInstallTime }
                .getOrDefault(System.currentTimeMillis())
            graph.settings.ensureInstallTimestamp(firstInstall)
            // v3: DataStore folders → watch_sources. Detection/auto upload stay closed until this succeeds (§3.5).
            runCatching { io.github.stopthinkingman.kirok.data.sources.SourceMigrator(graph.db, graph.settings).runIfNeeded() }
            // v3: to-do checks SharedPreferences → summaries.todoStateJson (retried next start on failure).
            runCatching {
                if (!graph.settings.current().todosMigrated) {
                    val prefs = getSharedPreferences("todo_checks", MODE_PRIVATE)
                    val byRec = HashMap<Long, Set<String>>()
                    for ((k, v) in prefs.all) {
                        val id = k.removePrefix("rec-").toLongOrNull() ?: continue
                        byRec[id] = (v as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
                    }
                    graph.summaries.importTodoChecks(byRec)
                    graph.settings.setTodosMigrated(true)
                }
            }
            // v3: DataStore vocabulary → glossary_terms (§7.3 ③; retried next start on failure).
            runCatching { graph.glossary.migrateIfNeeded(graph.settings) }
            runCatching { graph.db.scanLedger().deleteOlderThan(System.currentTimeMillis() - io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity.KEEP_MS) }
            // What has been in the trash for 30 days.
            runCatching { graph.deletes.purgeExpired() }
            runCatching { graph.library.watch() }
            // Shares cancelled by a crash / process death leave copies nobody references (§9.2).
            runCatching { graph.imports.cleanupOrphans() }
            // §5.3: a recording whose process died is wrapped into M4A and listed as "복구된 녹음".
            runCatching { io.github.stopthinkingman.kirok.recorder.RecorderRecovery.run(this@KirokApp) }
            ExportFiles.cleanup(this@KirokApp)
            // v0.10.0: one-shot searchExtra backfill after upgrade. Skipped during a restore; failure retries next start.
            runCatching {
                val cur = graph.settings.current()
                if (!cur.searchExtraV1 && !cur.restoreInProgress) {
                    graph.searchIndexer.backfill()
                    graph.settings.setSearchExtraV1(true)
                }
            }
            val s = graph.settings.current()
            // Background detection only runs once the user has agreed to data transfer.
            if (s.consentGiven && s.onboardingDone) {
                WorkScheduler.scheduleBackground(this@KirokApp)
                // A signal that starts the process is usually lost: WorkManager finds ids of finished work (or an app swiped
                // away, which it takes for a force stop), registers all work anew and with that drops the run that was due.
                WorkScheduler.recheckAfterSignal(this@KirokApp)
                runCatching { graph.refreshModelCatalog(force = false) }
            }
            // Resume anything an interrupted process left runnable (on-device decode continues from its checkpoint).
            val runnableRows = graph.recordings.inStates(*io.github.stopthinkingman.kirok.worker.TranscribeQueue.RUNNABLE.toTypedArray())
                .filter(io.github.stopthinkingman.kirok.worker.TranscribeQueue::isRunnable)
            val hasOnDeviceJob = runnableRows.any { it.interactionId?.startsWith("dev:") == true }
            if (runnableRows.isNotEmpty() && (hasOnDeviceJob || s.sttEngine == io.github.stopthinkingman.kirok.network.stt.SttEngineId.ON_DEVICE || (s.consentGiven && s.onboardingDone))) {
                WorkScheduler.enqueueTranscribe(this@KirokApp, androidx.work.ExistingWorkPolicy.KEEP)
            }
            runCatching { graph.sweepSends() }
            runCatching { graph.sweepDetectLog() }
            // v0.11.0: speaker separations, their files and waiting summaries that a killed process left behind.
            runCatching { graph.separation.repair() }
            // Delete on-device checkpoints no recording refers to any more (finished or deleted).
            runCatching {
                io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore(java.io.File(filesDir, "stt-jobs"))
                    .sweepOrphans(System.currentTimeMillis()) { graph.recordings.onDeviceJobRefs() }
            }
        }
        registerNetworkRecovery()
    }

    /** The settings decide whether reports are on; only then is it looked up how the previous process ended. */
    private suspend fun checkErrorReports(previous: PreviousRun?) {
        val consentAt = graph.reportConsent.reconcile() ?: return
        ExitInfoReader.of(this).read(previous, BuildConfig.VERSION_CODE, consentAt)?.let { ErrorReporter.reports?.exit(it) }
        if (ErrorReporter.reports?.waitMs() != null) ReportSending.afterStart(this)
    }

    /**
     * Whoever uses the database first runs its migrations, and most callers above drop what goes wrong. So it is opened
     * once here to see it. The failure stays: every later use meets it as before.
     */
    private fun reportDatabase() {
        if (ErrorReporter.reports?.enabled != true) return
        try {
            graph.db.openHelper.writableDatabase
        } catch (e: Exception) {
            ErrorReporter.report(ReportDomain.DB, ReportCode.MIGRATION_FAILED, throwable = e)
        }
    }

    /** While the process is alive, retry pending summaries as soon as a network (e.g. Tailscale) comes up. */
    private fun registerNetworkRecovery() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                appScope.launch {
                    val s = graph.settings.current()
                    if (s.consentGiven && s.bridgeConfigured) WorkScheduler.enqueueSummarizePending(this@KirokApp)
                }
            }
        })
        // v3.1 §5-1: with a VPN (Tailscale) as the default network, joining Wi-Fi may not change the default network,
        // and WorkManager's Wi-Fi kicks may never fire. While the process lives, an unmetered Wi-Fi/Ethernet coming up wakes
        // both queues; the workers decide per item again ([io.github.stopthinkingman.kirok.util.NetworkGate]).
        runCatching {
            val wifi = android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()
            cm.registerNetworkCallback(wifi, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appScope.launch {
                        val s = graph.settings.current()
                        if (s.consentGiven && s.wifiOnly) WorkScheduler.onNetworkPolicyChanged(this@KirokApp)
                        // §6.1: a backup held by Wi-Fi only (or with audio waiting) runs now.
                        if (s.pcBackupActive && (graph.backup.dirtyCount() > 0 || s.backupAudio)) WorkScheduler.enqueueBackup(this@KirokApp)
                        // §4.3: Google Drive backup held for Wi-Fi / with audio waiting runs now.
                        if (s.gdriveBackupActive && (graph.backup.driveDirty(s) || s.gdriveAudio)) WorkScheduler.enqueueDriveBackup(this@KirokApp)
                        if (s.webLibraryActive) WorkScheduler.enqueueLibrarySync(this@KirokApp)
                        // On-device model downloads waiting for Wi-Fi continue now.
                        runCatching { graph.sttModels.rekickWaiting() }
                    }
                }
            })
        }
    }
}

val android.content.Context.graph: AppGraph
    get() = (applicationContext as KirokApp).graph
