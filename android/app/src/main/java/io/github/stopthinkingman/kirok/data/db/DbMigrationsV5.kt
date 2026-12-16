package io.github.stopthinkingman.kirok.data.db

/**
 * MIGRATION_4_5 (VOICE_FINGERPRINT_PLAN.md §3). Statements match `schemas/…/5.json`; MigrationSqlV5Test
 * verifies them against the exported schema and MigrationDbTest runs v1→v5 on real SQLite.
 */
object DbMigrationsV5 {
    val STATEMENTS: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `voice_profiles` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `isSelf` INTEGER NOT NULL DEFAULT 0, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_voice_profiles_name` ON `voice_profiles` (`name`)",
        "CREATE TABLE IF NOT EXISTS `voice_samples` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `profileId` INTEGER NOT NULL, `modelId` TEXT NOT NULL, `dim` INTEGER NOT NULL, `vector` BLOB NOT NULL, `channel` TEXT NOT NULL, `speechMs` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, FOREIGN KEY(`profileId`) REFERENCES `voice_profiles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_voice_samples_profileId` ON `voice_samples` (`profileId`)",
        "CREATE TABLE IF NOT EXISTS `speaker_voice` (`recordingId` INTEGER NOT NULL, `speaker` TEXT NOT NULL, `modelId` TEXT NOT NULL, `vector` BLOB NOT NULL, `channel` TEXT NOT NULL, `speechMs` INTEGER NOT NULL, `consistency` REAL NOT NULL, `matchedProfileId` INTEGER, `score` REAL, `decision` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`recordingId`, `speaker`), FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "ALTER TABLE `speaker_aliases` ADD COLUMN `profileId` INTEGER",
    )
}
