package io.github.stopthinkingman.kirok.data.prefs

import io.github.stopthinkingman.kirok.voice.PendingVoice
import io.github.stopthinkingman.kirok.voice.VoicePending
import io.github.stopthinkingman.kirok.network.stt.*

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import io.github.stopthinkingman.kirok.data.folders.FolderRules
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.summaries.SummaryHold
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val cipher: SecretCipher,
    private val holdPending: suspend () -> Unit,
) {
    constructor(context: Context, cipher: SecretCipher, holdPending: suspend () -> Unit) :
        this(context.applicationContext.settingsStore, cipher, holdPending)

    private val listSer = ListSerializer(String.serializer())
    private val mapSer = MapSerializer(String.serializer(), Long.serializer())
    private val lenient = Json { ignoreUnknownKeys = true }

    /** Internal so `BackupCoverageTest` can enumerate every key (BACKUP_PLAN §2.4). */
    internal object K {
        val CONSENT = booleanPreferencesKey("consent")
        val CONSENT_AT = longPreferencesKey("consent_at")
        val ONBOARDING = booleanPreferencesKey("onboarding_done")
        val INSTALL_TS = longPreferencesKey("install_ts")
        val FOLDERS = stringPreferencesKey("folders")
        val SAF_SINCE = stringPreferencesKey("saf_since")
        val SAF = stringPreferencesKey("saf_trees")
        val AUTO_VOICE = booleanPreferencesKey("auto_voice")
        val AUTO_CALL = booleanPreferencesKey("auto_call")
        val MIN_SEC = intPreferencesKey("min_sec")
        val BUDGET = longPreferencesKey("budget_micros")
        val CELL = longPreferencesKey("cell_limit")
        val PROVIDERS = stringPreferencesKey("providers")
        val VOCAB = stringPreferencesKey("vocab")
        val LAST_PERIODIC = longPreferencesKey("last_periodic")
        val LAST_SCAN = longPreferencesKey("last_scan")
        val ENGINE = stringPreferencesKey("stt_engine")
        val STT_ONDEVICE_MODEL = stringPreferencesKey("stt_ondevice_model")
        val ONDEVICE_CHARGE_ONLY = booleanPreferencesKey("v50_charge_only")
        val DIARIZE_ENABLED = booleanPreferencesKey("v50_diarize")
        val DIARIZE_SPEAKERS = intPreferencesKey("v50_diarize_speakers")
        val DIARIZE_CHARGE_ONLY_LONG = booleanPreferencesKey("v50_diarize_charge_only_long")
        val POST_DIARIZE = booleanPreferencesKey("v110_post_diarize")
        val PC_SAVED_IDS = stringPreferencesKey("v110_pc_saved_ids")
        val NO_SINK_IDS = stringSetPreferencesKey("v50_no_sink_ids")
        val PREFER_COST = booleanPreferencesKey("stt_prefer_cost")
        val PROVIDER = stringPreferencesKey("stt_mai_provider")
        val GEMINI_MODEL = stringPreferencesKey("stt_gemini_model")
        val MAI_MODEL = stringPreferencesKey("stt_mai_model")
        val MODEL_CATALOG_JSON = stringPreferencesKey("stt_model_catalog_json")
        val MODEL_CATALOG_FETCHED = longPreferencesKey("stt_model_catalog_fetched_ms")
        val ROUTER = stringPreferencesKey("enc_openrouter_key")
        val AZURE = stringPreferencesKey("enc_azure_speech_key")
        val ENDPOINT = stringPreferencesKey("stt_azure_endpoint")
        val TARGETS = stringSetPreferencesKey("stt_consented_engines")
        val GEMINI_KEY = stringPreferencesKey("enc_gemini_key")
        val BRIDGE_URL = stringPreferencesKey("enc_bridge_url")
        val BRIDGE_TOKEN = stringPreferencesKey("enc_bridge_token")
        val FOLDER_SINCE = stringPreferencesKey("watch_folder_since")
        val EXCLUDED = stringPreferencesKey("excluded_folders")
        val DEFAULT_TEMPLATE = stringPreferencesKey("default_template")
        val CAPABILITIES = stringPreferencesKey("bridge_capabilities_scoped")
        val THEME = stringPreferencesKey("theme_mode")
        val SOURCES_MIGRATED = booleanPreferencesKey("v3_sources_migrated")
        val TODOS_MIGRATED = booleanPreferencesKey("v3_todos_migrated")
        val GLOSSARY_MIGRATED = booleanPreferencesKey("v3_glossary_migrated")
        val SHOW_RECORD = booleanPreferencesKey("v3_show_record_button")
        val RECORD_AUTO = booleanPreferencesKey("v3_record_auto_process")
        val RECORDER_NOTICE = booleanPreferencesKey("v3_recorder_notice_shown")
        val CROSS_ASK_NOTICE = booleanPreferencesKey("v3_cross_ask_notice_shown")
        /** M2: the one-time notice before the first glossary registration from a suggestion. */
        val TERM_NOTICE = booleanPreferencesKey("term_notice_shown")
        val HOME_SORT = stringPreferencesKey("v3_home_sort")
        val GLOBAL_AUTO_RULE = stringPreferencesKey("v3_global_auto_rule")
        val SUMMARY_LANGUAGE = stringPreferencesKey("v3_summary_language")
        val LOCK_CALLS = booleanPreferencesKey("lock_calls")
        val WIFI_ONLY = booleanPreferencesKey("v31_wifi_only")
        val AUTO_RESEND = booleanPreferencesKey("v150_auto_resend")
        val INDEX_OFFER = booleanPreferencesKey("v31_index_offer_shown")
        val INDEX_FILTER = stringPreferencesKey("v31_index_filter")
        val CHECKLIST_ACKED = stringSetPreferencesKey("v32_checklist_acked")
        val CHECKLIST_HIDDEN = booleanPreferencesKey("v32_checklist_hidden")
        // ---- v0.4 backup (device-bound, never exported; enc_backup_key is a secret)
        val BACKUP_DEVICE_ID = stringPreferencesKey("backup_device_id")
        val BACKUP_PC = booleanPreferencesKey("backup_pc_enabled")
        val BACKUP_AUDIO = booleanPreferencesKey("backup_audio")
        val BACKUP_AUDIO_WIFI = booleanPreferencesKey("backup_audio_wifi_only")
        val BACKUP_PHOTOS = booleanPreferencesKey("backup_photos")
        val BACKUP_SAF_TREE = stringPreferencesKey("backup_saf_tree")
        val BACKUP_LAST_OK = longPreferencesKey("backup_last_ok_ms")
        val BACKUP_LAST_SNAPSHOT = stringPreferencesKey("backup_last_snapshot")
        val RESTORE_IN_PROGRESS = booleanPreferencesKey("restore_in_progress")
        val BACKUP_LAST_TRY = longPreferencesKey("backup_last_try_ms")
        val BACKUP_FAIL_NOTIFIED = longPreferencesKey("backup_fail_notified_ms")
        val BACKUP_PC_INTRO = booleanPreferencesKey("backup_pc_intro_shown")
        val BACKUP_KEY = stringPreferencesKey("enc_backup_key")
        // ---- v0.4.1 voice fingerprint
        val VOICE_ID = booleanPreferencesKey("voice_id_enabled")
        val VOICE_MODEL = stringPreferencesKey("voice_model_id")
        val VOICE_PENDING = stringPreferencesKey("v110_voice_pending")
        val VOICE_OFF_COUNT = intPreferencesKey("v152_voice_off_count")
        val VOICE_OFF_TOLD = booleanPreferencesKey("v110_voice_off_told")
        val VOICE_RESTORED_CLOSED = booleanPreferencesKey("v110_voice_restored_closed")
        val VOICE_CHIP_CLOSED = stringPreferencesKey("v110_voice_chip_closed")
        val VOICE_AUTO_LEARN = booleanPreferencesKey("voice_auto_learn")
        val VOICE_AUTO_AGREED = booleanPreferencesKey("v110_voice_auto_agreed")
        val VOICE_BACKUP_PC = booleanPreferencesKey("voice_backup_pc")
        // ---- v0.6.0 Google Drive backup (GDRIVE_BACKUP_PLAN §4.1)
        val GDRIVE_ENABLED = booleanPreferencesKey("gdrive_enabled")
        val GDRIVE_AUDIO = booleanPreferencesKey("gdrive_audio")
        val GDRIVE_VOICE = booleanPreferencesKey("gdrive_voice")
        val GDRIVE_PLAIN_OK = booleanPreferencesKey("gdrive_plain_ok")
        val GDRIVE_FOLDER_ID = stringPreferencesKey("gdrive_folder_id")
        val GDRIVE_LAST_SEQ = longPreferencesKey("gdrive_last_seq")
        val GDRIVE_LAST_OK = longPreferencesKey("gdrive_last_ok_ms")
        val GDRIVE_LAST_TRY = longPreferencesKey("gdrive_last_try_ms")
        val GDRIVE_FAIL_NOTIFIED = longPreferencesKey("gdrive_fail_notified_ms")
        val GDRIVE_NEEDS_RECONNECT = booleanPreferencesKey("gdrive_needs_reconnect")
        val GDRIVE_INTRO = booleanPreferencesKey("gdrive_intro_shown")
        val GDRIVE_LAST_FP = stringPreferencesKey("gdrive_last_fp")
        val GDRIVE_ACCOUNT = stringPreferencesKey("enc_gdrive_account")
        // ---- v0.14.0 readable files, PC web library
        val READABLE_PC = booleanPreferencesKey("readable_pc")
        val READABLE_DRIVE = booleanPreferencesKey("readable_drive")
        val READABLE_FOLDER = booleanPreferencesKey("readable_folder")
        val WEB_LIBRARY = booleanPreferencesKey("web_library_enabled")
        val WEB_LIBRARY_SYNC = longPreferencesKey("web_library_last_sync_ms")
        val SUMMARY_HOLD = stringPreferencesKey("summary_hold")
        val SEARCH_EXTRA_V1 = booleanPreferencesKey("search_extra_v1")
        // ---- v0.12.0 error reports: the consent belongs to this phone and is never restored
        val ERROR_REPORT = booleanPreferencesKey("error_report_enabled")
        val ERROR_REPORT_AT = longPreferencesKey("error_report_consent_at")
        val ERROR_REPORT_VER = intPreferencesKey("error_report_consent_ver")
    }

    /** Set by the app graph: a restorable setting changed → global backup mark (recordingId 0, §2.5). */
    @Volatile var onRestorableChanged: suspend () -> Unit = {}

    private suspend fun editRestorable(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        store.edit(block)
        runCatching { onRestorableChanged() }
    }

    val settings: Flow<AppSettings> = store.data.map { it.toSettings() }

    suspend fun current(): AppSettings = settings.first()

    private fun Preferences.toSettings(): AppSettings {
        val d = AppSettings()
        fun list(k: Preferences.Key<String>, def: List<String>) =
            this[k]?.let { runCatching { Json.decodeFromString(listSer, it) }.getOrNull() } ?: def
        fun secret(k: Preferences.Key<String>) = this[k]?.let { cipher.decrypt(it) }.orEmpty()
        return AppSettings(
            consentGiven = this[K.CONSENT] ?: false,
            consentAtMs = this[K.CONSENT_AT] ?: 0,
            onboardingDone = this[K.ONBOARDING] ?: false,
            installTimestampMs = this[K.INSTALL_TS] ?: 0,
            watchFolders = list(K.FOLDERS, d.watchFolders),
            safSince = this[K.SAF_SINCE]?.let { runCatching { Json.decodeFromString(mapSer, it) }.getOrNull() }.orEmpty(),
            safTreeUris = list(K.SAF, d.safTreeUris),
            autoVoice = this[K.AUTO_VOICE] ?: d.autoVoice,
            autoCall = this[K.AUTO_CALL] ?: d.autoCall,
            minDurationSec = this[K.MIN_SEC] ?: d.minDurationSec,
            monthlyBudgetMicros = this[K.BUDGET] ?: d.monthlyBudgetMicros,
            cellularLimitBytes = this[K.CELL] ?: d.cellularLimitBytes,
            providerPriority = list(K.PROVIDERS, d.providerPriority),
            vocabulary = list(K.VOCAB, d.vocabulary),
            lastPeriodicRunMs = this[K.LAST_PERIODIC] ?: 0,
            lastScanMs = this[K.LAST_SCAN] ?: 0,
            sttEngine = SttEngineId.entries.find { it.key == this[K.ENGINE] } ?: SttEngineId.GEMINI,
            sttPreferCost = this[K.PREFER_COST] ?: false,
            sttOnDeviceModel = this[K.STT_ONDEVICE_MODEL]?.takeIf { it.isNotBlank() }.orEmpty(),
            onDeviceChargeOnly = this[K.ONDEVICE_CHARGE_ONLY] ?: false,
            diarizeEnabled = this[K.DIARIZE_ENABLED] ?: d.diarizeEnabled,
            diarizeSpeakers = (this[K.DIARIZE_SPEAKERS] ?: 0).let { if (it in 2..6) it else 0 },
            diarizeChargeOnlyLong = this[K.DIARIZE_CHARGE_ONLY_LONG] ?: false,
            postDiarize = this[K.POST_DIARIZE] ?: true,
            noSinkIds = this[K.NO_SINK_IDS] ?: emptySet(),
            maiProvider = if (this[K.PROVIDER] == "azure") MaiProvider.AZURE else MaiProvider.OPENROUTER,
            geminiModelOverride = this[K.GEMINI_MODEL].orEmpty(),
            maiModelOverride = this[K.MAI_MODEL].orEmpty(),
            modelCatalogJson = this[K.MODEL_CATALOG_JSON].orEmpty(),
            modelCatalogFetchedMs = this[K.MODEL_CATALOG_FETCHED] ?: 0L,
            openRouterKey = secret(K.ROUTER),
            azureSpeechKey = secret(K.AZURE),
            azureEndpoint = this[K.ENDPOINT].orEmpty(),
            consentedEngines = this[K.TARGETS] ?: if (this[K.CONSENT] == true) setOf("gemini") else emptySet(),
            geminiApiKey = secret(K.GEMINI_KEY),
            bridgeUrl = secret(K.BRIDGE_URL),
            bridgeToken = secret(K.BRIDGE_TOKEN),
            watchFolderSince = this[K.FOLDER_SINCE]?.let { runCatching { Json.decodeFromString(mapSer, it) }.getOrNull() } ?: d.watchFolderSince,
            excludedFolders = list(K.EXCLUDED, d.excludedFolders),
            defaultTemplate = this[K.DEFAULT_TEMPLATE]?.let { RecordingType.fromWire(it) } ?: d.defaultTemplate,
            bridgeCapabilities = this[K.CAPABILITIES]
                ?.let { runCatching { lenient.decodeFromString(BridgeCapabilities.serializer(), it) }.getOrNull() } ?: d.bridgeCapabilities,
            themeMode = this[K.THEME]?.let { v -> ThemeMode.entries.firstOrNull { it.name == v } } ?: d.themeMode,
            sourcesMigrated = this[K.SOURCES_MIGRATED] ?: false,
            todosMigrated = this[K.TODOS_MIGRATED] ?: false,
            glossaryMigrated = this[K.GLOSSARY_MIGRATED] ?: false,
            showRecordButton = this[K.SHOW_RECORD] ?: d.showRecordButton,
            recordAutoProcess = this[K.RECORD_AUTO] ?: d.recordAutoProcess,
            recorderNoticeShown = this[K.RECORDER_NOTICE] ?: false,
            crossAskNoticeShown = this[K.CROSS_ASK_NOTICE] ?: false,
            termNoticeShown = this[K.TERM_NOTICE] ?: false,
            homeSort = this[K.HOME_SORT] ?: d.homeSort,
            globalAutoRule = this[K.GLOBAL_AUTO_RULE],
            summaryLanguage = this[K.SUMMARY_LANGUAGE] ?: d.summaryLanguage,
            lockCalls = this[K.LOCK_CALLS] ?: false,
            wifiOnly = this[K.WIFI_ONLY] ?: d.wifiOnly,
            autoResend = this[K.AUTO_RESEND] ?: d.autoResend,
            indexOfferShown = this[K.INDEX_OFFER] ?: false,
            indexFilter = this[K.INDEX_FILTER],
            checklistAcked = this[K.CHECKLIST_ACKED] ?: emptySet(),
            checklistHidden = this[K.CHECKLIST_HIDDEN] ?: false,
            backupDeviceId = this[K.BACKUP_DEVICE_ID].orEmpty(),
            backupPcEnabled = this[K.BACKUP_PC] ?: false,
            backupAudio = this[K.BACKUP_AUDIO] ?: false,
            backupAudioWifiOnly = this[K.BACKUP_AUDIO_WIFI] ?: true,
            backupPhotos = this[K.BACKUP_PHOTOS] ?: true,
            backupSafTree = this[K.BACKUP_SAF_TREE],
            backupLastOkMs = this[K.BACKUP_LAST_OK] ?: 0,
            backupLastSnapshot = this[K.BACKUP_LAST_SNAPSHOT],
            restoreInProgress = this[K.RESTORE_IN_PROGRESS] ?: false,
            backupLastTryMs = this[K.BACKUP_LAST_TRY] ?: 0,
            backupFailNotifiedMs = this[K.BACKUP_FAIL_NOTIFIED] ?: 0,
            backupPcIntroShown = this[K.BACKUP_PC_INTRO] ?: false,
            backupKey = secret(K.BACKUP_KEY),
            backupKeyStored = !this[K.BACKUP_KEY].isNullOrEmpty(),
            voiceIdEnabled = this[K.VOICE_ID] ?: false,
            voiceEverSet = this[K.VOICE_ID] != null,
            voiceOffTold = this[K.VOICE_OFF_TOLD] ?: false,
            voiceRestoredClosed = this[K.VOICE_RESTORED_CLOSED] ?: false,
            voiceChipClosed = ids(this[K.VOICE_CHIP_CLOSED]).toSet(),
            voiceModelId = this[K.VOICE_MODEL] ?: d.voiceModelId,
            voiceAutoLearn = this[K.VOICE_AUTO_AGREED] == true && this[K.VOICE_AUTO_LEARN] != false,
            voiceAutoAgreed = this[K.VOICE_AUTO_AGREED] == true,
            voiceBackupPc = this[K.VOICE_BACKUP_PC] ?: false,
            readablePc = this[K.READABLE_PC], readableDrive = this[K.READABLE_DRIVE], readableFolder = this[K.READABLE_FOLDER],
            webLibraryEnabled = this[K.WEB_LIBRARY] ?: false,
            webLibraryLastSyncMs = this[K.WEB_LIBRARY_SYNC] ?: 0,
            gdriveEnabled = this[K.GDRIVE_ENABLED] ?: false,
            gdriveAudio = this[K.GDRIVE_AUDIO] ?: false,
            gdriveVoice = this[K.GDRIVE_VOICE] ?: false,
            gdrivePlainOk = this[K.GDRIVE_PLAIN_OK] ?: false,
            gdriveFolderId = this[K.GDRIVE_FOLDER_ID]?.takeIf { it.isNotBlank() },
            gdriveLastSeq = this[K.GDRIVE_LAST_SEQ] ?: -1L,
            gdriveLastOkMs = this[K.GDRIVE_LAST_OK] ?: 0L,
            gdriveLastTryMs = this[K.GDRIVE_LAST_TRY] ?: 0L,
            gdriveFailNotifiedMs = this[K.GDRIVE_FAIL_NOTIFIED] ?: 0L,
            gdriveNeedsReconnect = this[K.GDRIVE_NEEDS_RECONNECT] ?: false,
            gdriveIntroShown = this[K.GDRIVE_INTRO] ?: false,
            gdriveLastFp = this[K.GDRIVE_LAST_FP].orEmpty(),
            errorReportEnabled = this[K.ERROR_REPORT] ?: false,
            errorReportConsentAtMs = this[K.ERROR_REPORT_AT] ?: 0L,
            errorReportConsentVersion = this[K.ERROR_REPORT_VER] ?: 0,
            gdriveAccount = secret(K.GDRIVE_ACCOUNT),
            searchExtraV1 = this[K.SEARCH_EXTRA_V1] ?: false,
        )
    }

    /** Switches one MediaStore folder on/off with the activation-time and exclusion rules of [FolderRules.toggle]. */
    suspend fun setFolderWatched(folder: String, watched: Boolean, nowMs: Long = System.currentTimeMillis()) = store.edit { p ->
        val cur = p.toSettings()
        val next = FolderRules.toggle(
            FolderRules.State(cur.watchFolders, cur.excludedFolders, cur.watchFolderSince), folder, watched, nowMs,
        )
        p[K.FOLDERS] = Json.encodeToString(listSer, next.watch)
        p[K.EXCLUDED] = Json.encodeToString(listSer, next.excluded)
        p[K.FOLDER_SINCE] = Json.encodeToString(mapSer, next.since)
    }

    suspend fun setDefaultTemplate(t: RecordingType) = editRestorable { it[K.DEFAULT_TEMPLATE] = t.wire }
    suspend fun setThemeMode(m: ThemeMode) = editRestorable { it[K.THEME] = m.name }
    suspend fun setBridgeCapabilities(source: AppSettings, c: BridgeCapabilities) =
        store.edit {
            if (it.toSettings().sameBridge(source)) {
                it[K.CAPABILITIES] = lenient.encodeToString(BridgeCapabilities.serializer(), c)
            }
        }

    suspend fun ensureInstallTimestamp(firstInstallMs: Long) {
        store.edit { if ((it[K.INSTALL_TS] ?: 0L) == 0L) it[K.INSTALL_TS] = firstInstallMs }
    }

    suspend fun setConsent(given: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val save: suspend () -> Unit = {
            store.edit {
                it[K.CONSENT] = given
                it[K.TARGETS] = if (given) setOf("gemini") else emptySet()
                it[K.CONSENT_AT] = if (given) nowMs else 0
                if (!given) { it[K.ONBOARDING] = false; it.errorReportsOff() }
            }
        }
        if (given) save() else onConsentWithdrawn(save)
    }

    /** Set by the app graph: error reports go with the consent. They are off before the settings are saved, which it has to do. */
    @Volatile var onConsentWithdrawn: suspend (save: suspend () -> Unit) -> Unit = { it() }

    /** Only for [io.github.stopthinkingman.kirok.report.ReportConsent]. */
    suspend fun turnErrorReportsOn(nowMs: Long, version: Int) =
        store.edit { it[K.ERROR_REPORT] = true; it[K.ERROR_REPORT_AT] = nowMs; it[K.ERROR_REPORT_VER] = version }

    suspend fun turnErrorReportsOff() = store.edit { it.errorReportsOff() }

    private fun androidx.datastore.preferences.core.MutablePreferences.errorReportsOff() {
        this[K.ERROR_REPORT] = false
        remove(K.ERROR_REPORT_AT)
        remove(K.ERROR_REPORT_VER)
    }

    /** v3 one-shot migrations outside Room (§9.2). Detection and auto upload stay closed until sources are migrated. */
    suspend fun setSourcesMigrated(v: Boolean) = store.edit { it[K.SOURCES_MIGRATED] = v }
    suspend fun setShowRecordButton(v: Boolean) = editRestorable { it[K.SHOW_RECORD] = v }
    suspend fun setRecordAutoProcess(v: Boolean) = editRestorable { it[K.RECORD_AUTO] = v }
    suspend fun setRecorderNoticeShown() = store.edit { it[K.RECORDER_NOTICE] = true }
    suspend fun setCrossAskNoticeShown() = store.edit { it[K.CROSS_ASK_NOTICE] = true }
    suspend fun setTermNoticeShown() = store.edit { it[K.TERM_NOTICE] = true }
    suspend fun setHomeSort(name: String) = editRestorable { it[K.HOME_SORT] = name }
    suspend fun setGlobalAutoRule(json: String?) = editRestorable { if (json == null) it.remove(K.GLOBAL_AUTO_RULE) else it[K.GLOBAL_AUTO_RULE] = json }
    suspend fun setSummaryLanguage(code: String) = editRestorable { it[K.SUMMARY_LANGUAGE] = code }
    suspend fun setLockCalls(v: Boolean) = editRestorable { it[K.LOCK_CALLS] = v }
    suspend fun setWifiOnly(v: Boolean) = editRestorable { it[K.WIFI_ONLY] = v }
    suspend fun setAutoResend(v: Boolean) = store.edit { it[K.AUTO_RESEND] = v }
    suspend fun setIndexOfferShown() = store.edit { it[K.INDEX_OFFER] = true }
    /** N8: only a [io.github.stopthinkingman.kirok.data.index.SavedIndexFilter] (period, length, kind) is ever stored here. */
    suspend fun setIndexFilter(f: io.github.stopthinkingman.kirok.data.index.SavedIndexFilter) = editRestorable { it[K.INDEX_FILTER] = f.encode() }
    suspend fun ackChecklist(id: String) = store.edit { it[K.CHECKLIST_ACKED] = (it[K.CHECKLIST_ACKED] ?: emptySet()) + id }
    suspend fun setChecklistHidden(v: Boolean) = store.edit { it[K.CHECKLIST_HIDDEN] = v }
    suspend fun setTodosMigrated(v: Boolean) = store.edit { it[K.TODOS_MIGRATED] = v }
    suspend fun setGlossaryMigrated(v: Boolean) = store.edit { it[K.GLOSSARY_MIGRATED] = v }

    suspend fun setOnboardingDone(done: Boolean) = store.edit { it[K.ONBOARDING] = done }

    suspend fun setWatchFolders(folders: List<String>) = store.edit {
        it[K.FOLDERS] = Json.encodeToString(listSer, folders.map(::normalizeFolder).filter { f -> f.isNotBlank() }.distinct())
    }

    suspend fun setSafTrees(uris: List<String>) = store.edit { p ->
        val current = p.toSettings()
        val now = System.currentTimeMillis()
        val since = uris.associateWith { uri ->
            if (uri in current.safTreeUris) current.safSince[uri] ?: current.installTimestampMs else now
        }
        p[K.SAF] = Json.encodeToString(listSer, uris.distinct())
        p[K.SAF_SINCE] = Json.encodeToString(mapSer, since)
    }

    suspend fun setAutoVoice(v: Boolean) = editRestorable { it[K.AUTO_VOICE] = v }
    suspend fun setAutoCall(v: Boolean) = editRestorable { it[K.AUTO_CALL] = v }
    suspend fun setMinDurationSec(v: Int) = editRestorable { it[K.MIN_SEC] = v.coerceIn(0, 3600) }
    suspend fun setMonthlyBudgetMicros(v: Long) = editRestorable { it[K.BUDGET] = v.coerceAtLeast(0) }
    suspend fun setCellularLimitBytes(v: Long) = editRestorable { it[K.CELL] = v.coerceAtLeast(0) }
    suspend fun setProviderPriority(v: List<String>) = editRestorable {
        it[K.PROVIDERS] = Json.encodeToString(listSer, v.filter { p -> p in AppSettings.ALL_PROVIDERS }.distinct())
    }
    suspend fun setVocabulary(v: List<String>) = store.edit {
        it[K.VOCAB] = Json.encodeToString(listSer, v.map(String::trim).filter(String::isNotEmpty).distinct().take(AppSettings.MAX_VOCABULARY))
    }
    suspend fun markPeriodicRun(nowMs: Long = System.currentTimeMillis()) = store.edit { it[K.LAST_PERIODIC] = nowMs }
    suspend fun markScan(nowMs: Long = System.currentTimeMillis()) = store.edit { it[K.LAST_SCAN] = nowMs }

    // A rejected submission may become retryable while its destination is changing.
    private val destinationLock = Mutex()

    internal suspend fun <T> withTranscriptionTarget(block: suspend (AppSettings) -> T): T =
        destinationLock.withLock { block(current()) }

    suspend fun selectEngine(id: SttEngineId) = withTranscriptionTarget { current ->
        // Commit the Room hold first. A failed settings write can only leave rows paused.
        if (current.sttEngine != id) holdPending()
        editRestorable {
            val targets = if (id == SttEngineId.AUTO) setOf(id.key, SttEngineId.GEMINI.key, SttEngineId.MAI_2_5.key) else setOf(id.key)
            it[K.TARGETS] = it.toSettings().consentedEngines + targets
            it[K.ENGINE] = id.key
        }
    }

    suspend fun setOnDeviceChargeOnly(v: Boolean) = editRestorable { it[K.ONDEVICE_CHARGE_ONLY] = v }
    suspend fun setOnDeviceDiarize(v: Boolean) = editRestorable { it[K.DIARIZE_ENABLED] = v }
    suspend fun setDiarizeChargeOnlyLong(v: Boolean) = editRestorable { it[K.DIARIZE_CHARGE_ONLY_LONG] = v }
    suspend fun setOnDeviceDiarizeSpeakers(n: Int) = editRestorable { it[K.DIARIZE_SPEAKERS] = if (n in 2..6) n else 0 }
    suspend fun setSummaryNoSink(recordingId: Long, excluded: Boolean) = store.edit { p ->
        val ids = (p[K.NO_SINK_IDS] ?: emptySet()).toMutableSet()
        if (excluded) ids.add(recordingId.toString()) else ids.remove(recordingId.toString())
        p[K.NO_SINK_IDS] = ids
    }

    // ---- v0.11.0 speakers added on the phone
    suspend fun setPostDiarize(v: Boolean) = store.edit { it[K.POST_DIARIZE] = v }

    /** Recordings whose summary the PC was asked to save (the newest ones); only those are ever sent again on our own. */
    suspend fun pcSavedIds(): List<Long> = pcSaved(store.data.first())

    suspend fun setPcSaved(id: Long, saved: Boolean) = store.edit { p ->
        val rest = pcSaved(p) - id
        p[K.PC_SAVED_IDS] = (if (saved) rest + id else rest).takeLast(PC_SAVED_MAX).joinToString(",")
    }

    private fun pcSaved(p: Preferences): List<Long> = ids(p[K.PC_SAVED_IDS])

    private fun ids(raw: String?): List<Long> = raw.orEmpty().split(',').mapNotNull { it.toLongOrNull() }

    suspend fun setSttOnDeviceModel(id: String) = editRestorable {
        val clean = id.trim()
        if (clean.isNotEmpty() && clean.matches(Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$"))) it[K.STT_ONDEVICE_MODEL] = clean
    }

    suspend fun setSttPreferCost(enabled: Boolean) = withTranscriptionTarget { current ->
        if (current.sttEngine == SttEngineId.AUTO && current.sttPreferCost != enabled) holdPending()
        editRestorable { it[K.PREFER_COST] = enabled }
    }

    suspend fun setMaiProvider(provider: MaiProvider) = withTranscriptionTarget { current ->
        if (current.maiProvider != provider) holdPending()
        editRestorable { it[K.PROVIDER] = provider.name.lowercase() }
    }

    suspend fun setGeminiModelOverride(model: String) = editRestorable {
        val clean = model.trim()
        if (clean.isEmpty()) it.remove(K.GEMINI_MODEL)
        else if (ModelCatalog.validModelId(clean)) it[K.GEMINI_MODEL] = clean
    }

    suspend fun setMaiModelOverride(model: String) = editRestorable {
        val clean = model.trim()
        if (clean.isEmpty()) it.remove(K.MAI_MODEL)
        else if (ModelCatalog.validModelId(clean)) it[K.MAI_MODEL] = clean
    }

    suspend fun setModelCatalog(rawJson: String, fetchedMs: Long = System.currentTimeMillis()) = store.edit {
        it[K.MODEL_CATALOG_JSON] = rawJson
        it[K.MODEL_CATALOG_FETCHED] = fetchedMs
    }

    suspend fun setMaiKey(provider: MaiProvider, key: String, endpoint: String) = store.edit {
        if (provider == MaiProvider.AZURE) {
            require(key.isBlank() || validAzureEndpoint(endpoint))
            it[K.ENDPOINT] = endpoint.trimEnd('/')
            putSecret(it, K.AZURE, key)
        } else putSecret(it, K.ROUTER, key)
    }

    suspend fun setGeminiApiKey(key: String) = store.edit { putSecret(it, K.GEMINI_KEY, key) }
    suspend fun setBridge(url: String, token: String) = store.edit {
        it.remove(K.CAPABILITIES)
        it.remove(K.SUMMARY_HOLD) // the refusal came from the previous bridge
        putSecret(it, K.BRIDGE_URL, url.trim().trimEnd('/'))
        putSecret(it, K.BRIDGE_TOKEN, token)
    }

    // ---- v0.10 summary backoff (shared by all summary works)
    suspend fun summaryHold(): SummaryHold = SummaryHold.decode(store.data.first()[K.SUMMARY_HOLD])
    /** Atomic: several summary works may report at once. */
    suspend fun updateSummaryHold(change: (SummaryHold) -> SummaryHold): SummaryHold {
        var out = SummaryHold()
        store.edit {
            out = change(SummaryHold.decode(it[K.SUMMARY_HOLD]))
            if (out == SummaryHold()) it.remove(K.SUMMARY_HOLD) else it[K.SUMMARY_HOLD] = out.encode()
        }
        return out
    }

    // ---- v0.4 backup
    suspend fun ensureBackupDeviceId(newId: () -> String): String {
        var id = ""
        store.edit { p -> id = p[K.BACKUP_DEVICE_ID]?.takeIf { it.matches(DEVICE_ID) } ?: newId().also { p[K.BACKUP_DEVICE_ID] = it } }
        return id
    }
    /** PC restore with "이 백업을 이어서 사용": the phone continues the restored set (§4.5). */
    suspend fun adoptBackupDeviceId(id: String) = store.edit { if (id.matches(DEVICE_ID)) it[K.BACKUP_DEVICE_ID] = id }
    suspend fun setBackupPcEnabled(v: Boolean) = store.edit { it[K.BACKUP_PC] = v }
    suspend fun setBackupAudio(v: Boolean) = store.edit { it[K.BACKUP_AUDIO] = v }
    suspend fun setBackupAudioWifiOnly(v: Boolean) = store.edit { it[K.BACKUP_AUDIO_WIFI] = v }
    suspend fun setBackupPhotos(v: Boolean) = store.edit { it[K.BACKUP_PHOTOS] = v }
    suspend fun setBackupSafTree(uri: String?) = store.edit { if (uri == null) it.remove(K.BACKUP_SAF_TREE) else it[K.BACKUP_SAF_TREE] = uri }
    suspend fun markBackupOk(snapshotId: String, nowMs: Long) = store.edit {
        it[K.BACKUP_LAST_OK] = nowMs
        it[K.BACKUP_LAST_SNAPSHOT] = snapshotId
        it[K.BACKUP_FAIL_NOTIFIED] = 0L
    }
    suspend fun markBackupTry(nowMs: Long) = store.edit { it[K.BACKUP_LAST_TRY] = nowMs }
    suspend fun markBackupFailNotified(nowMs: Long) = store.edit { it[K.BACKUP_FAIL_NOTIFIED] = nowMs }
    suspend fun setBackupPcIntroShown() = store.edit { it[K.BACKUP_PC_INTRO] = true }
    suspend fun setRestoreInProgress(v: Boolean) = store.edit { it[K.RESTORE_IN_PROGRESS] = v }
    suspend fun setSearchExtraV1(v: Boolean) = store.edit { it[K.SEARCH_EXTRA_V1] = v }
    /** Derived file-backup key, wrapped with the device Keystore (never exported, §5.4). Blank = forget. */
    suspend fun setBackupKey(base64: String?) = store.edit { putSecret(it, K.BACKUP_KEY, base64.orEmpty()) }

    // ---- v0.4.1 voice fingerprint
    /** The only place that turns it on. Called by VoiceLearner alone, which is called by the consent screen alone (VoiceConsentPathTest). */
    suspend fun turnVoiceOn(agreed: Boolean) = store.edit { it[K.VOICE_ID] = true; if (agreed) it[K.VOICE_AUTO_AGREED] = true }
    /** Off, and in the same step nothing is left to learn later. */
    suspend fun turnVoiceOff() = store.edit { it[K.VOICE_ID] = false; it.remove(K.VOICE_PENDING); it[K.VOICE_OFF_COUNT] = (it[K.VOICE_OFF_COUNT] ?: 0) + 1 }
    /** Goes up each time it is turned off: what began before must not store anything after it is turned on again. */
    suspend fun voiceOffCount(): Int = store.data.first()[K.VOICE_OFF_COUNT] ?: 0

    /** Names whose voice is still to be learned. */
    suspend fun voicePending(): List<PendingVoice> = VoicePending.parse(store.data.first()[K.VOICE_PENDING])
    /** Only while on: what was named while off is never learned later. False: off. */
    suspend fun addVoicePending(vararg p: PendingVoice): Boolean {
        var on = false
        store.edit { on = it[K.VOICE_ID] == true; if (on) it[K.VOICE_PENDING] = VoicePending.encode(p.fold(VoicePending.parse(it[K.VOICE_PENDING]), VoicePending::add)) }
        return on
    }
    /** [change] of the entry that [p] still is; null removes it. An entry written again meanwhile is left alone. */
    suspend fun changeVoicePending(p: PendingVoice, change: PendingVoice?) = store.edit {
        val all = VoicePending.parse(it[K.VOICE_PENDING])
        if (p in all) it[K.VOICE_PENDING] = VoicePending.encode(all.mapNotNull { e -> if (e == p) change else e })
    }

    suspend fun dropVoicePending(gone: Collection<PendingVoice>) = store.edit {
        it[K.VOICE_PENDING] = VoicePending.encode(VoicePending.parse(it[K.VOICE_PENDING]).filterNot(gone.toSet()::contains))
    }

    suspend fun setVoiceOffTold() = store.edit { it[K.VOICE_OFF_TOLD] = true }
    suspend fun closeVoiceRestored() = store.edit { it[K.VOICE_RESTORED_CLOSED] = true }
    /** The hint about speakers in the header of one recording was closed. */
    suspend fun closeVoiceChip(id: Long) = store.edit { it[K.VOICE_CHIP_CLOSED] = (ids(it[K.VOICE_CHIP_CLOSED]) - id + id).takeLast(PC_SAVED_MAX).joinToString(",") }
    /**
     * The user turned voice fingerprints off and no restore is running. A switch that was never set is not "off" here: it
     * looks the same as lost settings, or as a new phone whose restored voices wait for the switch. A settings file that
     * cannot be read throws (this store has no corruption handler that would replace it with defaults).
     */
    suspend fun voiceTurnedOff(): Boolean {
        val p = store.data.first()
        return p[K.VOICE_ID] == false && p[K.RESTORE_IN_PROGRESS] != true
    }
    suspend fun setVoiceModelId(id: String) = store.edit { it[K.VOICE_MODEL] = id }
    suspend fun setVoiceAutoLearn(v: Boolean) = store.edit { it[K.VOICE_AUTO_LEARN] = v }
    suspend fun setVoiceBackupPc(v: Boolean) = store.edit { it[K.VOICE_BACKUP_PC] = v }

    // ---- v0.14.0 readable files, PC web library
    suspend fun setReadable(where: io.github.stopthinkingman.kirok.data.library.ReadableRunner.Where, on: Boolean) = store.edit {
        it[when (where) {
            io.github.stopthinkingman.kirok.data.library.ReadableRunner.Where.PC -> K.READABLE_PC
            io.github.stopthinkingman.kirok.data.library.ReadableRunner.Where.DRIVE -> K.READABLE_DRIVE
            io.github.stopthinkingman.kirok.data.library.ReadableRunner.Where.FOLDER -> K.READABLE_FOLDER
        }] = on
    }
    suspend fun setWebLibrary(on: Boolean) = store.edit { it[K.WEB_LIBRARY] = on; if (!on) it.remove(K.WEB_LIBRARY_SYNC) }
    suspend fun markWebLibrarySync(nowMs: Long) = store.edit { it[K.WEB_LIBRARY_SYNC] = nowMs }

    // ---- v0.6.0 Google Drive backup
    suspend fun setGdriveEnabled(v: Boolean) = store.edit { it[K.GDRIVE_ENABLED] = v }
    suspend fun setGdriveAudio(v: Boolean) = store.edit { it[K.GDRIVE_AUDIO] = v }
    suspend fun setGdriveVoice(v: Boolean) = store.edit { it[K.GDRIVE_VOICE] = v }
    suspend fun setGdrivePlainOk(v: Boolean) = store.edit { it[K.GDRIVE_PLAIN_OK] = v }
    suspend fun setGdriveFolderId(id: String?) = store.edit { if (id.isNullOrBlank()) it.remove(K.GDRIVE_FOLDER_ID) else it[K.GDRIVE_FOLDER_ID] = id }
    suspend fun setGdriveIntroShown() = store.edit { it[K.GDRIVE_INTRO] = true }
    suspend fun setGdriveNeedsReconnect(v: Boolean) = store.edit { it[K.GDRIVE_NEEDS_RECONNECT] = v }
    suspend fun setGdriveAccount(email: String) = store.edit { putSecret(it, K.GDRIVE_ACCOUNT, email) }
    suspend fun markGdriveTry(nowMs: Long) = store.edit { it[K.GDRIVE_LAST_TRY] = nowMs }
    suspend fun markGdriveFailNotified(nowMs: Long) = store.edit { it[K.GDRIVE_FAIL_NOTIFIED] = nowMs }
    suspend fun markGdriveSeqOnly(seq: Long) = store.edit { it[K.GDRIVE_LAST_SEQ] = seq }
    suspend fun markGdriveOk(seq: Long, fingerprint: String, nowMs: Long) = store.edit {
        it[K.GDRIVE_LAST_SEQ] = seq
        it[K.GDRIVE_LAST_FP] = fingerprint
        it[K.GDRIVE_LAST_OK] = nowMs
        it[K.GDRIVE_FAIL_NOTIFIED] = 0L
    }
    /** Disconnect (§4.6): clears every local Drive setting (Drive files are left untouched). */
    suspend fun clearGdriveState() = store.edit { p ->
        p.remove(K.GDRIVE_ENABLED); p.remove(K.GDRIVE_AUDIO); p.remove(K.GDRIVE_VOICE); p.remove(K.GDRIVE_PLAIN_OK)
        p.remove(K.GDRIVE_FOLDER_ID); p.remove(K.GDRIVE_LAST_SEQ); p.remove(K.GDRIVE_LAST_OK); p.remove(K.GDRIVE_LAST_TRY)
        p.remove(K.GDRIVE_FAIL_NOTIFIED); p.remove(K.GDRIVE_NEEDS_RECONNECT); p.remove(K.GDRIVE_INTRO)
        p.remove(K.GDRIVE_LAST_FP); p.remove(K.GDRIVE_ACCOUNT); p.remove(K.READABLE_DRIVE)
    }

    /** Restorable settings only (allow-list, [io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.RESTORABLE]). */
    suspend fun exportRestorable(): Map<String, kotlinx.serialization.json.JsonPrimitive> {
        val p = store.data.first()
        return p.asMap().entries
            .filter { it.key.name in io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.RESTORABLE }
            .mapNotNull { (k, v) -> io.github.stopthinkingman.kirok.data.backup.BackupSettingsPolicy.toJson(v)?.let { k.name to it } }
            .sortedBy { it.first }.toMap(LinkedHashMap())
    }

    /**
     * Empty-device restore with "설정도 가져오기" ticked (§6.3/§6.4 ⑤). Every value goes through the normal setter (range
     * checks). `stt_engine` goes through [selectEngine]: the user saw the engine and destination in the preview.
     * [remapTemplateRule] rewrites `custom:<id>` keys of the global auto rule.
     */
    suspend fun applyRestored(values: Map<String, kotlinx.serialization.json.JsonPrimitive>, remapTemplateRule: (String) -> String?) {
        fun b(k: String) = values[k]?.content?.toBooleanStrictOrNull()
        fun l(k: String) = values[k]?.content?.toLongOrNull()
        fun s(k: String) = values[k]?.takeIf { it.isString }?.content
        b("auto_voice")?.let { setAutoVoice(it) }
        b("auto_call")?.let { setAutoCall(it) }
        l("min_sec")?.let { setMinDurationSec(it.toInt()) }
        l("budget_micros")?.let { setMonthlyBudgetMicros(it) }
        l("cell_limit")?.let { setCellularLimitBytes(it) }
        s("providers")?.let { raw -> runCatching { Json.decodeFromString(listSer, raw) }.getOrNull()?.let { setProviderPriority(it) } }
        s("default_template")?.let { w -> RecordingType.fromWire(w)?.let { setDefaultTemplate(it) } }
        s("theme_mode")?.let { v -> ThemeMode.entries.firstOrNull { it.name == v }?.let { setThemeMode(it) } }
        b("v3_show_record_button")?.let { setShowRecordButton(it) }
        b("v3_record_auto_process")?.let { setRecordAutoProcess(it) }
        s("v3_home_sort")?.let { setHomeSort(it) }
        s("v3_global_auto_rule")?.let { setGlobalAutoRule(remapTemplateRule(it)) }
        s("v3_summary_language")?.let { setSummaryLanguage(it) }
        b("lock_calls")?.let { setLockCalls(it) }
        b("v31_wifi_only")?.let { setWifiOnly(it) }
        s("v31_index_filter")?.let { raw -> editRestorable { p -> p[K.INDEX_FILTER] = raw } }
        b("stt_prefer_cost")?.let { setSttPreferCost(it) }
        s("stt_mai_provider")?.let { setMaiProvider(if (it == "azure") MaiProvider.AZURE else MaiProvider.OPENROUTER) }
        s("stt_gemini_model")?.let { setGeminiModelOverride(it) }
        s("stt_mai_model")?.let { setMaiModelOverride(it) }
        s("stt_engine")?.let { key -> SttEngineId.entries.firstOrNull { it.key == key }?.let { selectEngine(it) } }
    }

    private fun putSecret(p: androidx.datastore.preferences.core.MutablePreferences, k: Preferences.Key<String>, v: String) {
        if (v.isBlank()) p.remove(k) else p[k] = cipher.encrypt(v.trim())
    }

    companion object {
        private const val PC_SAVED_MAX = 500
        private val DEVICE_ID = Regex("^[0-9a-f]{32}$")

        /** Keys [applyRestored] handles; must equal BackupSettingsPolicy.RESTORABLE (checked by BackupCoverageTest). */
        val RESTORE_HANDLED = setOf(
            "auto_voice", "auto_call", "min_sec", "budget_micros", "cell_limit", "providers", "default_template", "theme_mode",
            "v3_show_record_button", "v3_record_auto_process", "v3_home_sort", "v3_global_auto_rule", "v3_summary_language",
            "lock_calls", "v31_wifi_only", "v31_index_filter", "stt_prefer_cost", "stt_mai_provider", "stt_gemini_model", "stt_mai_model", "stt_engine",
        )

        fun normalizeFolder(f: String): String {
            val t = f.trim().trim('/')
            return if (t.isEmpty()) "" else "$t/"
        }
    }
}
