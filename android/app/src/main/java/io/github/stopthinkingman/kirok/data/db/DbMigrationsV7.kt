package io.github.stopthinkingman.kirok.data.db

/**
 * MIGRATION_6_7 (v0.11.0: where a voice sample came from, on-device speaker separation jobs). Statements match
 * `schemas/…/7.json`; MigrationSqlV7Test verifies them against the exported schema and MigrationDbTest runs v1→v7.
 * Every sample stored before was confirmed by the user, hence the default. Who gave a name stored before is not known:
 * it counts as the user's.
 */
object DbMigrationsV7 {
    val STATEMENTS: List<String> = listOf(
        "ALTER TABLE `voice_samples` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'user'",
        "ALTER TABLE `voice_samples` ADD COLUMN `sourceRecordingId` INTEGER",
        "ALTER TABLE `voice_samples` ADD COLUMN `sourceSpeaker` TEXT",
        "ALTER TABLE `speaker_aliases` ADD COLUMN `byApp` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `voice_profiles` ADD COLUMN `uid` TEXT NOT NULL DEFAULT ''",
        "UPDATE `voice_profiles` SET `uid` = lower(hex(randomblob(16)))",
        "CREATE TABLE IF NOT EXISTS `diarize_jobs` (`recordingId` INTEGER NOT NULL, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL DEFAULT 0, `reason` TEXT, `manual` INTEGER NOT NULL DEFAULT 0, `transcriptKey` TEXT, `holdSummary` INTEGER NOT NULL DEFAULT 0, `summaryReleased` INTEGER NOT NULL DEFAULT 0, `holdUntilMs` INTEGER, `createdAtMs` INTEGER NOT NULL, `people` INTEGER NOT NULL DEFAULT 0, `speakersRev` INTEGER, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`recordingId`), FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    )
}
