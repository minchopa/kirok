package io.github.stopthinkingman.kirok.data.prefs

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

    private object K {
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
        val PREFER_COST = booleanPreferencesKey("stt_prefer_cost")
        val PROVIDER = stringPreferencesKey("stt_mai_provider")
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
        val HOME_SORT = stringPreferencesKey("v3_home_sort")
        val GLOBAL_AUTO_RULE = stringPreferencesKey("v3_global_auto_rule")
        val SUMMARY_LANGUAGE = stringPreferencesKey("v3_summary_language")
        val LOCK_CALLS = booleanPreferencesKey("lock_calls")
        val WIFI_ONLY = booleanPreferencesKey("v31_wifi_only")
        val INDEX_OFFER = booleanPreferencesKey("v31_index_offer_shown")
        val INDEX_FILTER = stringPreferencesKey("v31_index_filter")
        val CHECKLIST_ACKED = stringSetPreferencesKey("v32_checklist_acked")
        val CHECKLIST_HIDDEN = booleanPreferencesKey("v32_checklist_hidden")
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
            maiProvider = if (this[K.PROVIDER] == "azure") MaiProvider.AZURE else MaiProvider.OPENROUTER,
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
            homeSort = this[K.HOME_SORT] ?: d.homeSort,
            globalAutoRule = this[K.GLOBAL_AUTO_RULE],
            summaryLanguage = this[K.SUMMARY_LANGUAGE] ?: d.summaryLanguage,
            lockCalls = this[K.LOCK_CALLS] ?: false,
            wifiOnly = this[K.WIFI_ONLY] ?: d.wifiOnly,
            indexOfferShown = this[K.INDEX_OFFER] ?: false,
            indexFilter = this[K.INDEX_FILTER],
            checklistAcked = this[K.CHECKLIST_ACKED] ?: emptySet(),
            checklistHidden = this[K.CHECKLIST_HIDDEN] ?: false,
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

    suspend fun setDefaultTemplate(t: RecordingType) = store.edit { it[K.DEFAULT_TEMPLATE] = t.wire }
    suspend fun setThemeMode(m: ThemeMode) = store.edit { it[K.THEME] = m.name }
    suspend fun setBridgeCapabilities(source: AppSettings, c: BridgeCapabilities) =
        store.edit {
            if (it.toSettings().sameBridge(source)) {
                it[K.CAPABILITIES] = lenient.encodeToString(BridgeCapabilities.serializer(), c)
            }
        }

    suspend fun ensureInstallTimestamp(firstInstallMs: Long) {
        store.edit { if ((it[K.INSTALL_TS] ?: 0L) == 0L) it[K.INSTALL_TS] = firstInstallMs }
    }

    suspend fun setConsent(given: Boolean, nowMs: Long = System.currentTimeMillis()) =
        store.edit {
            it[K.CONSENT] = given
            it[K.TARGETS] = if (given) setOf("gemini") else emptySet()
            it[K.CONSENT_AT] = if (given) nowMs else 0
            if (!given) it[K.ONBOARDING] = false
        }

    /** v3 one-shot migrations outside Room (§9.2). Detection and auto upload stay closed until sources are migrated. */
    suspend fun setSourcesMigrated(v: Boolean) = store.edit { it[K.SOURCES_MIGRATED] = v }
    suspend fun setShowRecordButton(v: Boolean) = store.edit { it[K.SHOW_RECORD] = v }
    suspend fun setRecordAutoProcess(v: Boolean) = store.edit { it[K.RECORD_AUTO] = v }
    suspend fun setRecorderNoticeShown() = store.edit { it[K.RECORDER_NOTICE] = true }
    suspend fun setCrossAskNoticeShown() = store.edit { it[K.CROSS_ASK_NOTICE] = true }
    suspend fun setHomeSort(name: String) = store.edit { it[K.HOME_SORT] = name }
    suspend fun setGlobalAutoRule(json: String?) = store.edit { if (json == null) it.remove(K.GLOBAL_AUTO_RULE) else it[K.GLOBAL_AUTO_RULE] = json }
    suspend fun setSummaryLanguage(code: String) = store.edit { it[K.SUMMARY_LANGUAGE] = code }
    suspend fun setLockCalls(v: Boolean) = store.edit { it[K.LOCK_CALLS] = v }
    suspend fun setWifiOnly(v: Boolean) = store.edit { it[K.WIFI_ONLY] = v }
    suspend fun setIndexOfferShown() = store.edit { it[K.INDEX_OFFER] = true }
    /** N8: only a [io.github.stopthinkingman.kirok.data.index.SavedIndexFilter] (period, length, kind) is ever stored here. */
    suspend fun setIndexFilter(f: io.github.stopthinkingman.kirok.data.index.SavedIndexFilter) = store.edit { it[K.INDEX_FILTER] = f.encode() }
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

    suspend fun setAutoVoice(v: Boolean) = store.edit { it[K.AUTO_VOICE] = v }
    suspend fun setAutoCall(v: Boolean) = store.edit { it[K.AUTO_CALL] = v }
    suspend fun setMinDurationSec(v: Int) = store.edit { it[K.MIN_SEC] = v.coerceIn(0, 3600) }
    suspend fun setMonthlyBudgetMicros(v: Long) = store.edit { it[K.BUDGET] = v.coerceAtLeast(0) }
    suspend fun setCellularLimitBytes(v: Long) = store.edit { it[K.CELL] = v.coerceAtLeast(0) }
    suspend fun setProviderPriority(v: List<String>) = store.edit {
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
        store.edit {
            val targets = if (id == SttEngineId.AUTO) setOf(id.key, SttEngineId.GEMINI.key, SttEngineId.MAI_2_5.key) else setOf(id.key)
            it[K.TARGETS] = it.toSettings().consentedEngines + targets
            it[K.ENGINE] = id.key
        }
    }

    suspend fun setSttPreferCost(enabled: Boolean) = withTranscriptionTarget { current ->
        if (current.sttEngine == SttEngineId.AUTO && current.sttPreferCost != enabled) holdPending()
        store.edit { it[K.PREFER_COST] = enabled }
    }

    suspend fun setMaiProvider(provider: MaiProvider) = withTranscriptionTarget { current ->
        if (current.maiProvider != provider) holdPending()
        store.edit { it[K.PROVIDER] = provider.name.lowercase() }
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
        putSecret(it, K.BRIDGE_URL, url.trim().trimEnd('/'))
        putSecret(it, K.BRIDGE_TOKEN, token)
    }

    private fun putSecret(p: androidx.datastore.preferences.core.MutablePreferences, k: Preferences.Key<String>, v: String) {
        if (v.isBlank()) p.remove(k) else p[k] = cipher.encrypt(v.trim())
    }

    companion object {
        fun normalizeFolder(f: String): String {
            val t = f.trim().trim('/')
            return if (t.isEmpty()) "" else "$t/"
        }
    }
}
