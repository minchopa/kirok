package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * DataStore key classification (BACKUP_PLAN §2.4). Export reads ONLY [RESTORABLE] keys (allow-list, not a deny-list);
 * `BackupCoverageTest` fails when a key of `SettingsRepository.K` is in none of the three groups or when an `enc_*` key
 * is not a secret.
 */
object BackupSettingsPolicy {
    /**
     * Do voice fingerprints go into a backup file? [choice]: what the user ticked; null: not touched. They are biometric
     * data, so a file without a password gets them only when ticked.
     */
    fun voiceInFile(choice: Boolean?, encrypted: Boolean): Boolean = choice ?: encrypted

    /** Restored only on an empty device and only when the user ticks "설정도 가져오기". */
    val RESTORABLE = setOf(
        "auto_voice", "auto_call", "min_sec", "budget_micros", "cell_limit", "providers", "default_template", "theme_mode",
        "v3_show_record_button", "v3_record_auto_process", "v3_home_sort", "v3_global_auto_rule", "v3_summary_language",
        "lock_calls", "v31_wifi_only", "v31_index_filter", "stt_prefer_cost", "stt_mai_provider", "stt_gemini_model", "stt_mai_model", "stt_engine",
    )

    /** Device-bound: never exported. */
    val DEVICE = setOf(
        "consent", "consent_at", "onboarding_done", "install_ts", "stt_consented_engines", "folders", "saf_trees", "saf_since",
        "watch_folder_since", "excluded_folders", "vocab", "last_periodic", "last_scan", "bridge_capabilities_scoped",
        "v3_sources_migrated", "v3_todos_migrated", "v3_glossary_migrated", "v3_recorder_notice_shown", "v3_cross_ask_notice_shown",
        "v31_index_offer_shown", "v32_checklist_acked", "v32_checklist_hidden", "stt_azure_endpoint",
        "stt_model_catalog_json", "stt_model_catalog_fetched_ms",
        // The backup feature's own settings.
        "backup_device_id", "backup_pc_enabled", "backup_audio", "backup_audio_wifi_only", "backup_photos", "backup_saf_tree",
        "backup_last_ok_ms", "backup_last_snapshot", "restore_in_progress", "summary_hold", "backup_last_try_ms", "backup_fail_notified_ms",
        "backup_pc_intro_shown",
        // Voice fingerprint feature state is device-bound like the backup feature's own settings.
        "voice_id_enabled", "voice_model_id", "voice_auto_learn", "voice_backup_pc",
        "v110_voice_pending", "v152_voice_off_count", "v110_voice_off_told", "v110_voice_restored_closed", "v110_voice_chip_closed", "v110_voice_auto_agreed",
        // On-device STT model selection/state is device-bound (models are not restored).
        "stt_ondevice_model", "v50_charge_only", "v50_diarize", "v50_diarize_speakers", "v50_diarize_charge_only_long",
        "v50_no_sink_ids", "v110_post_diarize", "v110_pc_saved_ids",
        // Google Drive backup settings (GDRIVE_BACKUP_PLAN §4.1): device-bound, only the account email is a secret.
        "gdrive_enabled", "gdrive_audio", "gdrive_voice", "gdrive_plain_ok", "gdrive_folder_id", "gdrive_last_seq",
        "gdrive_last_ok_ms", "gdrive_last_try_ms", "gdrive_fail_notified_ms", "gdrive_needs_reconnect", "gdrive_intro_shown",
        "gdrive_last_fp",
        // v0.10.0 searchExtra backfill completion: device-local derived index state.
        "search_extra_v1",
        // M2: one-time notice before the first suggested glossary registration (not restored).
        "term_notice_shown",
        // May cost money twice: chosen on each phone.
        "v150_auto_resend",
        // Error reports: agreed to on this phone only.
        "readable_pc", "readable_drive", "readable_folder", "web_library_enabled", "web_library_last_sync_ms",
        "error_report_enabled", "error_report_consent_at", "error_report_consent_ver",
    )

    /** Never exported, never logged. */
    val SECRET = setOf(
        "enc_gemini_key", "enc_openrouter_key", "enc_azure_speech_key", "enc_bridge_url", "enc_bridge_token", "enc_backup_key",
        "enc_gdrive_account",
    )

    /** Value → JSON (only the scalar types the restorable keys use). */
    fun toJson(v: Any?): JsonPrimitive? = when (v) {
        is Boolean -> JsonPrimitive(v)
        is Int -> JsonPrimitive(v)
        is Long -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        else -> null
    }

    /** Current device secrets that must never appear in an exported byte (2nd line of defence, §2.4). */
    fun secretsOf(s: AppSettings): List<String> =
        listOf(s.geminiApiKey, s.openRouterKey, s.azureSpeechKey, s.bridgeToken, s.bridgeUrl, s.backupKey, s.gdriveAccount)
            .map(String::trim).filter { it.length >= MIN_SECRET }

    private const val MIN_SECRET = 6

    /** True when [text] (an encoded object) contains a secret, raw or JSON-escaped. */
    fun leaks(text: String, secrets: List<String>): Boolean = secrets.any { s ->
        text.contains(s) || text.contains(Json.encodeToString(String.serializer(), s).removeSurrounding("\""))
    }
}
