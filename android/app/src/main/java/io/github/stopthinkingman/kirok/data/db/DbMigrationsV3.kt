package io.github.stopthinkingman.kirok.data.db

/**
 * MIGRATION_2_3 (V3_PLAUD_PLAN.md §7). Table/index statements are copied verbatim from `schemas/…/3.json`
 * (MigrationSqlTest keeps them honest; MigrationDbTest executes v1→v2→v3 on a real SQLite engine).
 */
object DbMigrationsV3 {
    /** Must equal `recordings_fts.createSql` in `schemas/.../3.json` (searchExtra added). */
    const val FTS_V3_CREATE =
        "CREATE VIRTUAL TABLE IF NOT EXISTS `recordings_fts` USING FTS4(`displayName` TEXT NOT NULL, `title` TEXT, `counterpart` TEXT, `transcriptText` TEXT, `summaryText` TEXT, `userNote` TEXT, `searchExtra` TEXT, tokenize=unicode61, content=`recordings`)"

    /**
     * The single v2 summary becomes the primary row of `summaries` (state DONE). `type` holds the enum name
     * ("MEETING"), so lower() yields the wire value. Every NOT NULL column without a default is listed.
     */
    const val MIGRATE_SUMMARIES =
        "INSERT INTO `summaries` (`recordingId`, `templateKey`, `templateName`, `templateHash`, `type`, `provider`, " +
            "`requestedProvider`, `includeMindmap`, `state`, `attempts`, `resultJson`, `plainText`, `firstLine`, `todoCount`, " +
            "`inputRev`, `isPrimary`, `createdAtMs`, `updatedAtMs`) " +
            "SELECT `id`, 'builtin:' || lower(COALESCE(`type`, 'MEMO')), '', '', lower(COALESCE(`type`, 'MEMO')), NULL, " +
            "`summaryProvider`, `includeMindmap`, 'DONE', 0, `summaryJson`, `summaryText`, `summaryFirstLine`, `todoCount`, " +
            "0, 1, `updatedAtMs`, `updatedAtMs` FROM `recordings` WHERE `summaryJson` IS NOT NULL AND `deletedAtMs` IS NULL"

    val STATEMENTS: List<String> = listOf(
        "ALTER TABLE `recordings` ADD COLUMN `sourceId` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `contentTimeMs` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `volume` TEXT",
        "ALTER TABLE `recordings` ADD COLUMN `transcriptRev` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `recordings` ADD COLUMN `collectionId` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `askExcluded` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `recordings` ADD COLUMN `searchExtra` TEXT",
        "CREATE INDEX IF NOT EXISTS `index_recordings_sourceId` ON `recordings` (`sourceId`)",
        "CREATE INDEX IF NOT EXISTS `index_recordings_collectionId` ON `recordings` (`collectionId`)",
        "CREATE INDEX IF NOT EXISTS `index_recordings_relativePath_displayName` ON `recordings` (`relativePath`, `displayName`)",
        "CREATE TABLE IF NOT EXISTS `watch_sources` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `kind` TEXT NOT NULL, `mode` TEXT NOT NULL, `volume` TEXT, `relativePath` TEXT, `treeUri` TEXT, `displayName` TEXT NOT NULL, `recursive` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `cutoffMs` INTEGER NOT NULL, `cutoffPreset` TEXT NOT NULL, `cutoffConfirmedAtMs` INTEGER, `autoProcess` INTEGER NOT NULL, `defaultTemplateKey` TEXT, `extraTemplateKeys` TEXT, `defaultCollectionId` INTEGER, `approvedUrisJson` TEXT, `approvedListOnly` INTEGER NOT NULL, `removedAtMs` INTEGER, `lastScanMs` INTEGER, `lastError` TEXT, `createdAtMs` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_watch_sources_treeUri` ON `watch_sources` (`treeUri`)",
        "CREATE INDEX IF NOT EXISTS `index_watch_sources_relativePath` ON `watch_sources` (`relativePath`)",
        "CREATE TABLE IF NOT EXISTS `scan_ledger` (`uri` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `modifiedMs` INTEGER NOT NULL, `sha256` TEXT, `recordingId` INTEGER, `verdict` TEXT NOT NULL, `seenAtMs` INTEGER NOT NULL, PRIMARY KEY(`uri`))",
        "CREATE INDEX IF NOT EXISTS `index_scan_ledger_seenAtMs` ON `scan_ledger` (`seenAtMs`)",
        "CREATE TABLE IF NOT EXISTS `summaries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `recordingId` INTEGER NOT NULL, `templateKey` TEXT NOT NULL, `templateName` TEXT NOT NULL, `templateHash` TEXT NOT NULL, `type` TEXT NOT NULL, `provider` TEXT, `requestedProvider` TEXT, `includeMindmap` INTEGER, `state` TEXT NOT NULL, `stateReason` TEXT, `bridgeJobId` TEXT, `idempotencyKey` TEXT, `attempts` INTEGER NOT NULL, `resultJson` TEXT, `plainText` TEXT, `firstLine` TEXT, `todoCount` INTEGER NOT NULL, `todoStateJson` TEXT, `inputRev` INTEGER NOT NULL, `inputNotesHash` TEXT, `isPrimary` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_summaries_recordingId_templateKey` ON `summaries` (`recordingId`, `templateKey`)",
        "CREATE INDEX IF NOT EXISTS `index_summaries_state` ON `summaries` (`state`)",
        "CREATE TABLE IF NOT EXISTS `summary_templates` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `icon` TEXT NOT NULL, `instructions` TEXT NOT NULL, `sectionsJson` TEXT NOT NULL, `language` TEXT NOT NULL, `includeMindmap` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, `deletedAtMs` INTEGER)",
        "CREATE TABLE IF NOT EXISTS `moments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `recordingId` INTEGER, `sessionId` INTEGER, `tMs` INTEGER NOT NULL, `text` TEXT, `photoPath` TEXT, `photoText` TEXT, `origin` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_moments_recordingId` ON `moments` (`recordingId`)",
        "CREATE INDEX IF NOT EXISTS `index_moments_sessionId` ON `moments` (`sessionId`)",
        "CREATE TABLE IF NOT EXISTS `recorder_sessions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `state` TEXT NOT NULL, `partPath` TEXT NOT NULL, `pendingUri` TEXT, `sampleCount` INTEGER NOT NULL, `startedAtMs` INTEGER NOT NULL, `pausedTotalMs` INTEGER NOT NULL, `pendingCaptureJson` TEXT, `title` TEXT, `resultRecordingId` INTEGER, `updatedAtMs` INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS `transcript_edits` (`recordingId` INTEGER NOT NULL, `wordStart` INTEGER NOT NULL, `text` TEXT, `speaker` TEXT, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`recordingId`, `wordStart`), FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE IF NOT EXISTS `polished_utterances` (`recordingId` INTEGER NOT NULL, `wordStart` INTEGER NOT NULL, `text` TEXT NOT NULL, `sourceHash` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`recordingId`, `wordStart`), FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE IF NOT EXISTS `glossary_terms` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `term` TEXT NOT NULL, `misheard` TEXT, `note` TEXT, `pinned` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_glossary_terms_term` ON `glossary_terms` (`term`)",
        "CREATE TABLE IF NOT EXISTS `ask_threads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `scopeJson` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS `ask_thread_messages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `threadId` INTEGER NOT NULL, `role` TEXT NOT NULL, `text` TEXT NOT NULL, `citationsJson` TEXT, `provider` TEXT, `createdAtMs` INTEGER NOT NULL, FOREIGN KEY(`threadId`) REFERENCES `ask_threads`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_ask_thread_messages_threadId` ON `ask_thread_messages` (`threadId`)",
        "CREATE TABLE IF NOT EXISTS `ask_thread_sources` (`messageId` INTEGER NOT NULL, `recordingId` INTEGER NOT NULL, `cited` INTEGER NOT NULL, PRIMARY KEY(`messageId`, `recordingId`), FOREIGN KEY(`messageId`) REFERENCES `ask_thread_messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_ask_thread_sources_recordingId` ON `ask_thread_sources` (`recordingId`)",
        "CREATE TABLE IF NOT EXISTS `collections` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `color` TEXT, `sortOrder` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL)",
        MIGRATE_SUMMARIES,
        // searchExtra becomes searchable: rebuild the external-content FTS table (Room recreates the triggers).
        "DROP TABLE IF EXISTS `recordings_fts`",
        FTS_V3_CREATE,
        "INSERT INTO `recordings_fts`(`recordings_fts`) VALUES('rebuild')",
    )
}
