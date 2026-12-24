package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.db.TombstoneTables

/**
 * What the backup does with every Room table and column (BACKUP_PLAN §2.4). Allow-list: a table or column that is
 * not classified here fails `BackupCoverageTest`, so a new column can never leak into (or silently miss) a backup.
 */
object BackupTables {
    /**
     * Per-recording rows exported inside a unit (all keyed by `recordingId`). `speaker_voice` is purged with a
     * recording but never exported (match results are derived from the audio). `correction_guesses` (M2) likewise:
     * pending guesses are derived again from the glossary; accepted ones already live in `transcript_edits`.
     */
    val UNIT_CHILDREN: List<String> = TombstoneTables.PURGED - "speaker_voice" - "correction_guesses" - "diarize_jobs"

    /** Global objects (one object per kind, ask threads one per thread; voice profiles/samples as one `voice` object). */
    val GLOBAL = listOf(
        "summary_templates", "glossary_terms", "collections", "watch_sources", "cost_ledger",
        "ask_threads", "ask_thread_messages", "ask_thread_sources",
        "voice_profiles", "voice_samples",
        // M2 단어 등록 추천 (no recording reference).
        "term_suggestions",
    )

    /** Never exported. */
    val EXCLUDED_TABLES = mapOf(
        "recordings_fts" to "derived; rebuilt after restore",
        "scan_ledger" to "device URIs; the tombstone SHA prevents re-billing",
        "recorder_sessions" to "in-progress recording tied to filesDir/recorder/",
        "speaker_voice" to "derived per-recording match cache; excluded from backups",
        "correction_guesses" to "pending guesses are derived; accepted ones live in transcript_edits",
        "diarize_jobs" to "state of work on this device; the speakers it found are in transcriptJson",
    )

    /** Run-time state that means nothing on another device (§2.3). */
    val EXCLUDED_COLUMNS: Map<String, Set<String>> = mapOf(
        "recordings" to setOf("interactionId", "remoteFileName", "bridgeJobId", "attempts", "searchExtra"),
        "summaries" to setOf("bridgeJobId", "idempotencyKey", "attempts"),
        // Session-only moments are not exported; photos travel as object hashes, never as paths.
        "moments" to setOf("sessionId", "photoPath"),
        // Only safe fields of a folder: device grants, approvals and scan state stay on the device (§3.3).
        "watch_sources" to setOf("treeUri", "cutoffConfirmedAtMs", "approvedUrisJson", "lastScanMs", "lastError"),
    )

    /** Exported under another name: `recordings.mediaUri` → unit `src_uri` (reference only, never restored). */
    val RENAMED_COLUMNS: Map<String, Map<String, String>> = mapOf(
        "recordings" to mapOf("mediaUri" to "src_uri"),
        "moments" to mapOf("photoPath" to "photo"),
    )

    fun excluded(table: String, column: String) = column in EXCLUDED_COLUMNS[table].orEmpty()

    // ---- Change marks (§2.5). Aux tables + triggers are (re)created on every open like DbGuards.UNIQUE_AUDIO_TRIGGER,
    // so Room's schema (schemas/…/7.json) is unchanged.

    const val DIRTY = "backup_dirty"
    const val META = "backup_meta"
    const val SEQ_KEY = "dirty_seq"
    /** Reserved recordingId for "a global object changed" (templates, glossary, folders, ask threads, settings). */
    const val GLOBAL_MARK = 0L

    const val CREATE_DIRTY = "CREATE TABLE IF NOT EXISTS `backup_dirty` (`recordingId` INTEGER PRIMARY KEY NOT NULL, `atMs` INTEGER NOT NULL)"
    const val CREATE_META = "CREATE TABLE IF NOT EXISTS `backup_meta` (`key` TEXT PRIMARY KEY NOT NULL, `value` TEXT)"
    const val SEED_SEQ = "INSERT OR IGNORE INTO `backup_meta` (`key`, `value`) VALUES ('dirty_seq', '0')"

    private const val NOW_MS = "CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)"

    /**
     * Trigger body. No conflict clause anywhere: the outer statement's clause (Room emits `UPDATE OR ABORT`,
     * `INSERT OR REPLACE`, …) overrides the ones inside a trigger, so `INSERT OR REPLACE` here would turn into ABORT and
     * fail the app's own write. DELETE + INSERT never conflicts. `atMs` is a strictly increasing sequence (not a clock)
     * so "delete the mark only if unchanged since it was read" can never match a newer change.
     */
    private fun body(ref: String) =
        "UPDATE `backup_meta` SET `value` = MAX(CAST(`value` AS INTEGER) + 1, $NOW_MS) WHERE `key` = 'dirty_seq'; " +
            "DELETE FROM `backup_dirty` WHERE `recordingId` = $ref; " +
            "INSERT INTO `backup_dirty` (`recordingId`, `atMs`) VALUES ($ref, " +
            "COALESCE((SELECT CAST(`value` AS INTEGER) FROM `backup_meta` WHERE `key` = 'dirty_seq'), $NOW_MS)); "

    /** A restorable setting changed (DataStore, no trigger can see it): global mark, same sequence rule. */
    fun markGlobal(sql: BackupSql) = sql.tx {
        body(GLOBAL_MARK.toString()).split("; ").map(String::trim).filter(String::isNotEmpty).forEach { sql.exec(it) }
    }

    private fun trigger(table: String, op: String, ref: String, cond: String?) =
        "CREATE TRIGGER IF NOT EXISTS `backup_dirty_${table}_${op.lowercase()}` AFTER $op ON `$table` " +
            (cond?.let { "WHEN $it " } ?: "") + "BEGIN ${body(ref)}END"

    /** Triggered tables → which recording the change belongs to. */
    val TRIGGERS: List<String> = buildList {
        for (op in listOf("INSERT", "UPDATE", "DELETE")) {
            val row = if (op == "DELETE") "OLD" else "NEW"
            add(trigger("recordings", op, "$row.`id`", null))
            for (t in UNIT_CHILDREN) {
                // Recorder session memos have recordingId NULL: without the guard the NOT NULL mark would fail the
                // memo write itself (R-24).
                val cond = if (t == "moments") "$row.`recordingId` IS NOT NULL" else null
                add(trigger(t, op, "$row.`recordingId`", cond))
            }
            for (t in GLOBAL) add(trigger(t, op, "$GLOBAL_MARK", null))
        }
        // An UPDATE that moves a moment away from a recording also changes the old recording.
        add(
            "CREATE TRIGGER IF NOT EXISTS `backup_dirty_moments_update_old` AFTER UPDATE ON `moments` " +
                "WHEN OLD.`recordingId` IS NOT NULL AND (NEW.`recordingId` IS NULL OR NEW.`recordingId` != OLD.`recordingId`) " +
                "BEGIN ${body("OLD.`recordingId`")}END",
        )
    }

    val STATEMENTS: List<String> = listOf(CREATE_DIRTY, CREATE_META, SEED_SEQ) + TRIGGERS
}
