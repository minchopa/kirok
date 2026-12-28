package io.github.stopthinkingman.kirok.data.prefs

import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.network.stt.*

import io.github.stopthinkingman.kirok.data.budget.BudgetGuard
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.voice.VoiceModels

enum class ThemeMode(val labelKo: String) { SYSTEM("시스템 설정"), LIGHT("라이트"), DARK("다크") }

data class AppSettings(
    val consentGiven: Boolean = false,
    val consentAtMs: Long = 0,
    val onboardingDone: Boolean = false,
    /** Only recordings added after this instant are processed automatically. */
    val installTimestampMs: Long = 0,
    val watchFolders: List<String> = DEFAULT_FOLDERS,
    /** Optional SAF tree URIs (for devices where recordings are not indexed by MediaStore). */
    val safTreeUris: List<String> = emptyList(),
    val safSince: Map<String, Long> = emptyMap(),
    val autoVoice: Boolean = true,
    val autoCall: Boolean = true,
    /** New recordings and those made in the app. The index of old recordings has its own ([IndexFilter.MIN_SEC]). */
    val minDurationSec: Int = 1,
    val monthlyBudgetMicros: Long = BudgetGuard.DEFAULT_MONTHLY_BUDGET_MICROS,
    val cellularLimitBytes: Long = UploadPolicy.DEFAULT_CELLULAR_LIMIT_BYTES,
    val providerPriority: List<String> = DEFAULT_PROVIDERS,
    val vocabulary: List<String> = emptyList(),
    val lastPeriodicRunMs: Long = 0,
    val lastScanMs: Long = 0,
    // Secrets (decrypted in memory only; encrypted at rest with the Android Keystore)
    val geminiApiKey: String = "",
    val bridgeUrl: String = "",
    val bridgeToken: String = "",
    // ---- v2
    /**
     * When each watched folder was switched on (normalized folder → epoch ms). Files added to a folder before it
     * was enabled are held (never auto-billed). A missing entry means "since install" (existing users, defaults).
     */
    val watchFolderSince: Map<String, Long> = emptyMap(),
    /** Sub-folders explicitly switched off under a watched parent (longest rule wins, see [FolderRules]). */
    val excludedFolders: List<String> = emptyList(),
    /** Template for voice recordings (call folders always use `call`). */
    val defaultTemplate: RecordingType = RecordingType.AUTO,
    /** Last capabilities reported by the bridge's /v1/health. */
    val bridgeCapabilities: BridgeCapabilities = BridgeCapabilities.LEGACY,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    // ---- v3
    /** DataStore folders were copied into `watch_sources` (closed-fail flag, §3.5). */
    val sourcesMigrated: Boolean = false,
    val todosMigrated: Boolean = false,
    val glossaryMigrated: Boolean = false,
    /** §5: home record button visible (설정 > 녹음). */
    val showRecordButton: Boolean = true,
    /** §5.1: queue a finished in-app recording without the end sheet (cost shown in a snackbar). */
    val recordAutoProcess: Boolean = true,
    /** §5.7: one-time notice before the first recording. */
    val recorderNoticeShown: Boolean = false,
    // ---- v3 Phase 2
    /** §6.7: one-time notice before the first multi-recording question. */
    val crossAskNoticeShown: Boolean = false,
    val termNoticeShown: Boolean = false,
    /** §6.8 home sort (enum name of [io.github.stopthinkingman.kirok.data.organize.RecordingSort]). */
    val homeSort: String = "NEWEST",
    /** §6.9 global extra template rule (JSON [io.github.stopthinkingman.kirok.data.summaries.AutoRule]); null = none. */
    val globalAutoRule: String? = null,
    /** §6.9 summary language ("" = same as the transcript). */
    val summaryLanguage: String = "",
    // ---- v3.1
    /** §1.1: transcription/summary/polish/Ask only over unmetered Wi-Fi/Ethernet, never mobile data (default off = v3 behaviour). */
    val wifiOnly: Boolean = false,
    /** v0.15.0 "실패하면 한 번 더 보내기": off, what may have been paid for never goes out again by itself. */
    val autoResend: Boolean = true,
    val lockCalls: Boolean = false,
    /** §2.2: the one-time home card with the automatic device index result. */
    val indexOfferShown: Boolean = false,
    /** §2.5: last index filter — period, length and kind only (JSON of [io.github.stopthinkingman.kirok.data.index.SavedIndexFilter]). */
    val indexFilter: String? = null,
    // ---- v0.2 (Kirok public release, RELEASE_PLAN §2.2)
    /** Start-checklist items the user marked done by hand (wire ids of [io.github.stopthinkingman.kirok.ui.home.ChecklistItem]). */
    val checklistAcked: Set<String> = emptySet(),
    /** The home start-checklist card was hidden (설정 > 도움말 reopens it). */
    val sttEngine: SttEngineId = SttEngineId.GEMINI,
    val sttPreferCost: Boolean = false,
    /** Catalog id of the model used by [SttEngineId.ON_DEVICE] (default resolved per distribution flavor). */
    /** Empty = resolve the distribution default from the bundled stt-catalog.json defaults field. */
    val sttOnDeviceModel: String = "",
    /** v0.5.0 M2: run on-device transcription only while charging (default off). */
    val onDeviceChargeOnly: Boolean = false,
    /** v0.5.0 M3: on-device speaker diarization (beta, default on). */
    val diarizeEnabled: Boolean = true,
    /** 0 = auto, 2..6 = fixed speaker count. */
    val diarizeSpeakers: Int = 0,
    /** Diarize long recordings (DiarizationRules.CHARGE_ONLY_MIN_MS) only while charging; the job waits after recognition. */
    val diarizeChargeOnlyLong: Boolean = false,
    /** Transcripts without speakers are separated on this phone afterwards (needs the two models; v0.11.0). */
    val postDiarize: Boolean = true,
    /** Recordings excluded from PC automatic-save sinks (recording id strings). */
    val noSinkIds: Set<String> = emptySet(),
    val maiProvider: MaiProvider = MaiProvider.OPENROUTER,
    val geminiModelOverride: String = "",
    val maiModelOverride: String = "",
    val modelCatalogJson: String = "",
    val modelCatalogFetchedMs: Long = 0,
    val openRouterKey: String = "",
    val azureSpeechKey: String = "",
    val azureEndpoint: String = "",
    val consentedEngines: Set<String> = if (consentGiven) setOf("gemini") else emptySet(),
    val checklistHidden: Boolean = false,
    // ---- v0.4 backup (BACKUP_PLAN §2.4: device-bound, never exported)
    val backupDeviceId: String = "",
    /** v0.12.0: the user agreed to send error reports ([io.github.stopthinkingman.kirok.report.ReportConsent]). */
    val errorReportEnabled: Boolean = false,
    val errorReportConsentAtMs: Long = 0,
    val errorReportConsentVersion: Int = 0,
    val backupPcEnabled: Boolean = false,
    val backupAudio: Boolean = false,
    val backupAudioWifiOnly: Boolean = true,
    val backupPhotos: Boolean = true,
    val backupSafTree: String? = null,
    val backupLastOkMs: Long = 0,
    val backupLastSnapshot: String? = null,
    val restoreInProgress: Boolean = false,
    val backupLastTryMs: Long = 0,
    val backupFailNotifiedMs: Long = 0,
    val backupPcIntroShown: Boolean = false,
    /** Secret: derived file-backup key (base64), decrypted in memory only. */
    val backupKey: String = "",
    /** An encrypted folder-backup key is saved (the user chose a password), whether or not it still decrypts. */
    val backupKeyStored: Boolean = false,
    // ---- v0.4.1 local voice fingerprint (VOICE_FINGERPRINT_PLAN)
    val voiceIdEnabled: Boolean = false,
    /** The user has chosen on or off on this phone; false on a new phone and after "나중에". */
    val voiceEverSet: Boolean = false,
    /** "음성 지문이 꺼져 있어…" was shown once; afterwards the speaker sheet says it. */
    val voiceOffTold: Boolean = false,
    /** The card about restored voices was closed. */
    val voiceRestoredClosed: Boolean = false,
    /** Recordings whose speaker hint was closed. */
    val voiceChipClosed: Set<Long> = emptySet(),
    val voiceModelId: String = VoiceModels.DEFAULT_ID,
    /**
     * A very sure automatic match also adds a voice sample; counts only while [voiceIdEnabled]. Never on without
     * [voiceAutoAgreed]; on by default with it.
     */
    val voiceAutoLearn: Boolean = false,
    /** Agreed to the text that tells of [voiceAutoLearn]. Not so for who turned fingerprints on before v0.11.0. */
    val voiceAutoAgreed: Boolean = false,
    /** Include local voice profiles/samples in PC automatic backups (default off). */
    val voiceBackupPc: Boolean = false,
    // ---- v0.6.0 Google Drive backup (GDRIVE_BACKUP_PLAN §4.1; device-bound, account email is a secret)
    val gdriveEnabled: Boolean = false,
    val gdriveAudio: Boolean = false,
    val gdriveVoice: Boolean = false,
    val gdrivePlainOk: Boolean = false,
    val gdriveFolderId: String? = null,
    val gdriveLastSeq: Long = -1L,
    val gdriveLastOkMs: Long = 0L,
    val gdriveLastTryMs: Long = 0L,
    val gdriveFailNotifiedMs: Long = 0L,
    val gdriveNeedsReconnect: Boolean = false,
    val gdriveIntroShown: Boolean = false,
    val gdriveLastFp: String = "",
    /** Secret: the connected Google account email (display + account pinning); never logged or exported. */
    val gdriveAccount: String = "",
    // ---- v0.14.0 readable files and the PC web library (null: never chosen)
    val readablePc: Boolean? = null,
    val readableDrive: Boolean? = null,
    val readableFolder: Boolean? = null,
    val webLibraryEnabled: Boolean = false,
    val webLibraryLastSyncMs: Long = 0,
    /** v0.10.0 one-shot searchExtra backfill completed (device-bound, never restored). */
    val searchExtraV1: Boolean = false,
) {
    // The readable files are not encrypted: with a backup password they have to be asked for.
    val readablePcOn: Boolean get() = readablePc ?: true
    val readableDriveOn: Boolean get() = readableDrive ?: !backupKeyStored
    val readableFolderOn: Boolean get() = readableFolder ?: !backupKeyStored
    val webLibraryActive: Boolean get() = consentGiven && webLibraryEnabled && bridgeConfigured && bridgeCapabilities.library
    /** PC backup is on and the connected bridge can store it. */
    val pcBackupActive: Boolean get() = consentGiven && backupPcEnabled && bridgeConfigured && bridgeCapabilities.backup

    /** Consent given and a Google account connected: restore / listing / delete are available. */
    val gdriveConnected: Boolean get() = consentGiven && gdriveAccount.isNotBlank()
    /** Automatic Drive backup is on (connected + enabled). Restore-only devices are connected but not active. */
    val gdriveBackupActive: Boolean get() = gdriveConnected && gdriveEnabled
    /** What decides whether a copy of a recording still waits for Google Drive. */
    val gdriveCopyRules: List<Any> get() = listOf(gdriveConnected, gdriveEnabled, gdriveAudio, backupKeyStored, backupKey, restoreInProgress)

    private val maiConfigured get() = when (maiProvider) {
        MaiProvider.OPENROUTER -> openRouterKey.isNotBlank()
        MaiProvider.AZURE -> azureSpeechKey.isNotBlank() && validAzureEndpoint(azureEndpoint)
    }
    val modelCatalog: ModelCatalog
        get() = modelCatalogJson.takeIf { it.isNotBlank() }
            ?.let { ModelCatalog.parse(it, BuildConfig.VERSION_CODE) }
            ?: ModelCatalog.BUILTIN

    val resolvedGeminiModel: ModelSpec get() = modelCatalog.resolveGemini(geminiModelOverride)
    val resolvedMaiModel: ModelSpec get() = modelCatalog.resolveMai(maiModelOverride)

    fun effectiveMicrosPerMinute(id: SttEngineId): Long = when (id) {
        SttEngineId.GEMINI -> resolvedGeminiModel.microsPerMinute
        SttEngineId.MAI_2_5 -> resolvedMaiModel.microsPerMinute
        SttEngineId.LOCAL_COHERE -> 0L
        SttEngineId.ON_DEVICE -> 0L
        SttEngineId.AUTO -> maxOf(resolvedGeminiModel.microsPerMinute, resolvedMaiModel.microsPerMinute)
    }

    fun resolveEngine(durationMs: Long) = if (sttEngine == SttEngineId.AUTO)
        SttRouter.resolve(
            durationMs, geminiConfigured, maiConfigured, sttPreferCost,
            geminiDiarizeMaxMs = resolvedGeminiModel.diarizeMaxMs ?: Long.MAX_VALUE,
            maiMaxMs = resolvedMaiModel.maxAudioMs ?: Long.MAX_VALUE,
        ) else sttEngine

    val sttBudget get() = BudgetGuard(effectiveMicrosPerMinute(sttEngine)) { duration ->
        effectiveMicrosPerMinute(resolveEngine(duration) ?: sttEngine)
    }
    fun costLabel(cost: Long) = when (sttEngine) {
        SttEngineId.LOCAL_COHERE -> "무료(내 PC)"
        SttEngineId.ON_DEVICE -> "무료(이 기기)"
        else -> io.github.stopthinkingman.kirok.data.budget.Money.format(cost)
    }
    val transcribeNotReadyReason get() = notReadyReason(sttEngine)
    /** On-device transcription sends no audio anywhere, so it needs no per-engine transfer consent. */
    fun engineConsented(id: SttEngineId): Boolean = id == SttEngineId.ON_DEVICE || id.key in consentedEngines
    fun notReadyReason(id: SttEngineId): String? = when {
        id == SttEngineId.ON_DEVICE -> null
        !consentGiven || id.key !in consentedEngines -> "데이터 전송 동의가 필요합니다"
        id == SttEngineId.AUTO && !geminiConfigured && !maiConfigured -> "설정에서 Gemini 또는 MAI API 키를 입력해 주세요"
        id == SttEngineId.GEMINI && !geminiConfigured -> "설정에서 Gemini API 키를 입력해 주세요"
        id == SttEngineId.MAI_2_5 && maiProvider == MaiProvider.AZURE ->
            if (azureSpeechKey.isBlank() || !validAzureEndpoint(azureEndpoint)) "Azure Speech 키와 리소스 엔드포인트를 확인해 주세요" else null
        id == SttEngineId.MAI_2_5 && openRouterKey.isBlank() -> "설정에서 OpenRouter API 키를 입력해 주세요"
        id == SttEngineId.LOCAL_COHERE && !bridgeConfigured -> "PC 브리지를 연결해 주세요"
        id == SttEngineId.LOCAL_COHERE && !bridgeCapabilities.transcribe -> LOCAL_DISABLED
        else -> null
    }

    fun sameBridge(other: AppSettings) = bridgeUrl == other.bridgeUrl && bridgeToken == other.bridgeToken

    val bridgeConfigured: Boolean get() = bridgeUrl.isNotBlank() && bridgeToken.isNotBlank()
    val geminiConfigured: Boolean get() = geminiApiKey.isNotBlank()

    /** Activation time of the folder rule governing [relativePath]. */
    fun folderActiveSinceMs(relativePath: String?): Long =
        FolderRules.activeSince(FolderRules.governingFolder(relativePath, watchFolders, excludedFolders), watchFolderSince, installTimestampMs)

    companion object {
        val DEFAULT_FOLDERS = listOf("Recordings/Voice Recorder/", "Recordings/Call/")
        val DEFAULT_PROVIDERS = listOf("agy", "claude", "codex")
        val ALL_PROVIDERS = listOf("agy", "claude", "codex")
        const val MAX_VOCABULARY = 1000
    }
}
