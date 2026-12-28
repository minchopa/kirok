package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.*

import android.content.Context
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.folders.FolderScanner
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.data.prefs.KeystoreSecretCipher
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.data.repo.DeleteCoordinator
import io.github.stopthinkingman.kirok.data.repo.RecordingRepository
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.gemini.GeminiTranscribeClient
import io.github.stopthinkingman.kirok.worker.RecordingDetector
import kotlinx.coroutines.async
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Minimal manual dependency graph (no DI framework for the MVP). */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext
    val db: AppDatabase by lazy { AppDatabase.build(appContext) }
    val settings: SettingsRepository by lazy { SettingsRepository(appContext, KeystoreSecretCipher(), recordings::holdPendingTranscriptions) }
    val reportConsent by lazy { io.github.stopthinkingman.kirok.report.ReportConsent(
        settings, io.github.stopthinkingman.kirok.report.ErrorReporter.reports,
        offered = io.github.stopthinkingman.kirok.report.ReportSending.offered,
        cancelSending = { io.github.stopthinkingman.kirok.report.ReportSending.cancel(appContext) },
    ) }
    val recordings: RecordingRepository by lazy {
        RecordingRepository(db, dropFiles = { dropSends(it); detectLog.delete(it) }, web = { readable.trash.of(it.id, it.deletedAtMs ?: 0) }) { ref ->
            // A deleted recording takes its on-device checkpoint (recognized text) with it.
            if (ref.startsWith("dev:")) {
                io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore(java.io.File(appContext.filesDir, "stt-jobs"))
                    .delete(ref.removePrefix("dev:"))
            }
        }
    }
    /** v0.11.2 what has been sent of a recording, and the pieces it was cut into. */
    internal val sends by lazy { SendStore(java.io.File(appContext.filesDir, SendStore.DIR)) }
    /** v0.15.0: since when a recording has been failing. */
    internal val retries by lazy { io.github.stopthinkingman.kirok.worker.RetryBook(java.io.File(appContext.filesDir, io.github.stopthinkingman.kirok.worker.RetryBook.DIR)) }
    internal val pieces by lazy { SplitAudio(appContext.cacheDir, AudioPreparer(appContext.cacheDir)) }
    /** The same people in the pieces of one recording. */
    val pieceSpeakers: PieceSpeakers get() = separation.pieceVoices

    fun dropSends(id: Long) {
        sends.delete(id)
        pieces.delete(id)
        retries.clear(id)
    }

    /** What no recording needs any more: it was deleted, or its transcript is there. */
    suspend fun sweepSends() = io.github.stopthinkingman.kirok.data.repo.sweepSends(sends.ids() + pieces.ids() + retries.ids(), recordings::get, ::dropSends)

    val imports: io.github.stopthinkingman.kirok.data.imports.ImportStager by lazy { io.github.stopthinkingman.kirok.data.imports.ImportStager(appContext, db) }
    val indexer: io.github.stopthinkingman.kirok.data.index.DeviceAudioIndexer by lazy { io.github.stopthinkingman.kirok.data.index.DeviceAudioIndexer(appContext, db) }
    /** How each recording was found; for the diagnostics only. */
    val detectLog by lazy { io.github.stopthinkingman.kirok.worker.DetectLog(java.io.File(appContext.filesDir, io.github.stopthinkingman.kirok.worker.DetectLog.DIR)) }
    /** Left by a deletion that was cut off. */
    suspend fun sweepDetectLog() = detectLog.ids().forEach { id -> if (recordings.get(id).let { it == null || io.github.stopthinkingman.kirok.data.repo.RecordingDeleter.isPurged(it) }) detectLog.delete(id) }
    val detector: RecordingDetector by lazy { RecordingDetector(appContext, recordings, settings, db, detectLog) }
    val sources: io.github.stopthinkingman.kirok.data.sources.WatchSourceRepository by lazy {
        io.github.stopthinkingman.kirok.data.sources.WatchSourceRepository(
            db.watchSources(),
            hasLiveRecordings = { id, tree -> db.recordings().countLiveForSource(id, tree?.trimEnd('/')?.plus("/document/%")) > 0 },
            releaseTree = { tree ->
                runCatching {
                    appContext.contentResolver.releasePersistableUriPermission(
                        android.net.Uri.parse(tree), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            },
        )
    }
    val summaries: io.github.stopthinkingman.kirok.data.summaries.SummaryStore by lazy { io.github.stopthinkingman.kirok.data.summaries.SummaryStore(db) }
    val photos by lazy { io.github.stopthinkingman.kirok.data.moments.PhotoStore(appContext) }
    val moments by lazy {
        io.github.stopthinkingman.kirok.data.moments.MomentStore(db, photos, io.github.stopthinkingman.kirok.data.moments.PhotoTextReader(appContext))
    }
    val glossary by lazy { io.github.stopthinkingman.kirok.data.glossary.GlossaryStore(db) }
    /** M2 추측 보정 (review layer) and its transcript editor (every text change keeps the guesses in step). */
    val guesses by lazy { io.github.stopthinkingman.kirok.data.guess.GuessStore(db) }
    /** M2 단어 등록 추천. */
    val termSuggestions by lazy { io.github.stopthinkingman.kirok.data.guess.TermSuggestStore(db, glossary) }
    val crossAsk by lazy { io.github.stopthinkingman.kirok.data.ask.CrossAskStore(db) }
    val organize by lazy { io.github.stopthinkingman.kirok.data.organize.OrganizeStore(db) }
    /** v0.10.0 derived searchExtra index maintenance. */
    val searchIndexer by lazy { io.github.stopthinkingman.kirok.data.search.SearchIndexer(db) }
    val folderScanner: FolderScanner by lazy { FolderScanner(appContext) }
    /** v0.4.0 backup and restore (BACKUP_PLAN §5, §6). */
    val backup: io.github.stopthinkingman.kirok.data.backup.BackupRunner by lazy { io.github.stopthinkingman.kirok.data.backup.BackupRunner(appContext, this) }
    /** v0.14.0 readable files (WEB_LIBRARY_PLAN §7). */
    val readable by lazy { io.github.stopthinkingman.kirok.data.library.ReadableRunner(appContext, this) }
    /** v0.14.0 "PC 웹 뷰어". */
    val library by lazy { io.github.stopthinkingman.kirok.data.library.LibraryRunner(appContext, this, (appContext as KirokApp).appScope) }
    /** v0.6.0 Google Drive authorization (GDRIVE_BACKUP_PLAN §3.1: Play services AuthorizationClient). */
    val driveAuth: io.github.stopthinkingman.kirok.data.gdrive.DriveAuth by lazy {
        io.github.stopthinkingman.kirok.data.gdrive.PlayDriveAuth(appContext) {
            settings.current().gdriveAccount.takeIf { it.isNotBlank() }
        }
    }
    val deletes: DeleteCoordinator by lazy {
        DeleteCoordinator(appContext, recordings, (appContext as KirokApp).appScope)
    }
    /** Recording playback through the media session service (notification, lock screen, mini player). */
    val playback by lazy { io.github.stopthinkingman.kirok.playback.PlaybackController(appContext) }
    /** v0.4.1 local voice fingerprint. */
    val voiceStore by lazy { io.github.stopthinkingman.kirok.voice.VoiceStore(
        db,
        enabled = { settings.current().voiceIdEnabled },
        autoEnabled = { settings.current().let { it.voiceIdEnabled && it.voiceAutoLearn && !it.restoreInProgress } },
        pending = settings::voicePending, dropPending = { settings.dropVoicePending(it) },
    ) }
    val voiceModels by lazy { io.github.stopthinkingman.kirok.voice.VoiceModelManager(sttModels) }
    val voiceAudio by lazy { io.github.stopthinkingman.kirok.voice.VoiceAudio(appContext) }
    val voiceIdentifier by lazy { io.github.stopthinkingman.kirok.voice.VoiceIdentifier(this) }
    /** Zero-friction voice learning (rename → remember, call chip, add-someone screen). */
    val voiceLearner by lazy { io.github.stopthinkingman.kirok.voice.VoiceLearner(this, (appContext as KirokApp).appScope) }
    /** v0.5.0 on-device transcription catalog and model manager. */
    val sttCatalog by lazy { io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog.load(appContext) }
    val sttModels by lazy { io.github.stopthinkingman.kirok.network.stt.ondevice.SttModelManager(
        appContext, http, sttCatalog,
        extraSupport = io.github.stopthinkingman.kirok.voice.VoiceModelManager.SUPPORT,
        legacyFile = { io.github.stopthinkingman.kirok.voice.VoiceModelManager.legacyFile(appContext.filesDir, it) },
        voiceModel = {
            settings.current().takeIf { it.voiceIdEnabled }?.let { s ->
                (io.github.stopthinkingman.kirok.voice.VoiceModels.byId(s.voiceModelId) ?: io.github.stopthinkingman.kirok.voice.VoiceModels.default).storeId
            }
        },
    ) { settings.current().wifiOnly } }

    /** v0.11.0 speakers for stored transcripts, and the start of the summaries. */
    val separation by lazy { io.github.stopthinkingman.kirok.worker.Separation(this) }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val modelCatalogClient: ModelCatalogClient by lazy { ModelCatalogClient(http) }

    suspend fun refreshModelCatalog(force: Boolean = false): Boolean {
        val s = settings.current()
        val now = System.currentTimeMillis()
        if (!force) {
            if (now - s.modelCatalogFetchedMs < ModelCatalog.REFRESH_INTERVAL_MS) return false
            if (!io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowed(io.github.stopthinkingman.kirok.util.NetworkGate.route(appContext), s.wifiOnly)) return false
        }
        val raw = modelCatalogClient.fetchRaw() ?: return false
        settings.setModelCatalog(raw, now)
        return true
    }

    fun engine(id: SttEngineId, s: AppSettings): TranscribeEngine = when (id) {
        SttEngineId.AUTO -> error("Resolve AUTO before creating a client")
        SttEngineId.GEMINI -> {
            val spec = s.resolvedGeminiModel
            GeminiEngineAdapter(
                client = gemini(s),
                caps = EngineCaps(spec.diarizeMaxMs, 1000, spec.maxAudioMs, true),
                modelWire = spec.id,
            )
        }
        SttEngineId.MAI_2_5 -> MaiTranscribeClient(http,
            if (s.maiProvider == MaiProvider.AZURE) s.azureSpeechKey else s.openRouterKey,
            s.maiProvider, s.azureEndpoint, AudioPreparer(appContext.cacheDir),
            modelSpec = s.resolvedMaiModel, gate = sendGate)
        SttEngineId.LOCAL_COHERE -> BridgeLocalSttClient(http, s.bridgeUrl, s.bridgeToken, sendGate) {
            settings.setBridgeCapabilities(s, BridgeClient.parseCapabilities(it))
        }
        SttEngineId.ON_DEVICE -> io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine(
            appContext, sttModels, s.sttOnDeviceModel, BuildConfig.FLAVOR,
            diarizeEnabled = s.diarizeEnabled, diarizeSpeakers = s.diarizeSpeakers,
            diarizeChargeOnlyLong = s.diarizeChargeOnlyLong,
            isCharging = { io.github.stopthinkingman.kirok.util.BatteryState.isCharging(appContext) },
        )
    }

    private val geminiFormats = io.github.stopthinkingman.kirok.network.gemini.RequestFormats()

    fun gemini(s: AppSettings): GeminiTranscribeClient =
        GeminiTranscribeClient(http = http, apiKey = { s.geminiApiKey }, model = s.resolvedGeminiModel.id, gate = sendGate, formats = geminiFormats)

    // Keep the capability refresh running even when the pairing screen closes.
    fun saveBridge(url: String, token: String, onSaved: () -> Unit) = (appContext as KirokApp).appScope.async {
        settings.setBridge(url, token)
        val saved = settings.current()
        if (!saved.bridgeConfigured) return@async null
        onSaved()
        val health = bridgeProbe(saved.bridgeUrl, saved.bridgeToken).health()
        settings.setBridgeCapabilities(saved, health.capabilities)
        health
    }

    fun bridge(s: AppSettings): BridgeClient =
        BridgeClient(http = http, baseUrl = s.bridgeUrl, token = s.bridgeToken, sendAllowed = ::bridgeSendAllowed)

    /** v3.1 W2 (review P1): re-read the latest Wi-Fi-only setting and network right before a content POST. */
    suspend fun bridgeSendAllowed(): Boolean = io.github.stopthinkingman.kirok.data.budget.UploadPolicy.routeAllowedNow(
        wifiOnly = { settings.current().wifiOnly },
        route = { io.github.stopthinkingman.kirok.util.NetworkGate.route(appContext) },
    )

    /** The same rule for every POST/PUT of the transcription engines and the Drive backup. */
    val sendGate = io.github.stopthinkingman.kirok.network.SendGate(::bridgeSendAllowed)

    /**
     * Ask AI is synchronous: the bridge caps a whole answer at 75 s, so reads wait 90 s (not the shared 120 s
     * client, and not the summary polling path).
     */
    private val askHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun bridgeAsk(s: AppSettings): BridgeClient =
        BridgeClient(http = askHttp, baseUrl = s.bridgeUrl, token = s.bridgeToken, sendAllowed = ::bridgeSendAllowed)

    /** Short-timeout client for health checks so the UI indicator never hangs. */
    fun bridgeProbe(url: String, token: String, sendAllowed: suspend () -> Boolean = { true }): BridgeClient = BridgeClient(
        http = http.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build(),
        baseUrl = url, token = token, sendAllowed = sendAllowed,
    )
}
