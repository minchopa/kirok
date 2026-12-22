package io.github.stopthinkingman.kirok.data.db

/**
 * MIGRATION_5_6 (M2 guess review + term suggestions). Statements match `schemas/…/6.json`; MigrationSqlV6Test
 * verifies them against the exported schema and MigrationDbTest runs v1→v6 on real SQLite.
 */
object DbMigrationsV6 {
    const val ADD_ORIGIN = "ALTER TABLE `transcript_edits` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'user'"

    val STATEMENTS: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `correction_guesses` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `recordingId` INTEGER NOT NULL, `wordStart` INTEGER NOT NULL, `fromText` TEXT NOT NULL, `toText` TEXT NOT NULL, `nth` INTEGER NOT NULL DEFAULT 0, `source` TEXT NOT NULL, `kind` TEXT, `confidence` TEXT, `reason` TEXT, `sourceHash` TEXT NOT NULL, `status` TEXT NOT NULL DEFAULT 'PENDING', `createdAtMs` INTEGER NOT NULL, `decidedAtMs` INTEGER, FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_correction_guesses_recordingId` ON `correction_guesses` (`recordingId`)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_correction_guesses_recordingId_wordStart_fromText_toText_nth_source` ON `correction_guesses` (`recordingId`, `wordStart`, `fromText`, `toText`, `nth`, `source`)",
        "CREATE TABLE IF NOT EXISTS `term_suggestions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `term` TEXT NOT NULL, `misheard` TEXT NOT NULL, `source` TEXT NOT NULL, `count` INTEGER NOT NULL DEFAULT 1, `status` TEXT NOT NULL DEFAULT 'PENDING', `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_term_suggestions_term_misheard` ON `term_suggestions` (`term`, `misheard`)",
        ADD_ORIGIN,
    )
}
