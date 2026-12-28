package io.github.stopthinkingman.kirok.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RecordingEntity::class, RecordingFtsEntity::class, SpeakerAliasEntity::class, CostLedgerEntity::class,
        AskMessageEntity::class, HighlightEntity::class,
        // v3
        WatchSourceEntity::class, ScanLedgerEntity::class, SummaryEntity::class, SummaryTemplateEntity::class,
        MomentEntity::class, RecorderSessionEntity::class, TranscriptEditEntity::class, PolishedUtteranceEntity::class,
        GlossaryTermEntity::class, AskThreadEntity::class, AskThreadMessageEntity::class, AskThreadSourceEntity::class,
        CollectionEntity::class,
        // v5
        VoiceProfileEntity::class, VoiceSampleEntity::class, SpeakerVoiceEntity::class,
        // v6
        CorrectionGuessEntity::class, TermSuggestionEntity::class,
        // v7
        DiarizeJobEntity::class,
    ],
    version = 7,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun recordings(): RecordingDao
    abstract fun speakerAliases(): SpeakerAliasDao
    abstract fun costLedger(): CostLedgerDao
    abstract fun askMessages(): AskMessageDao
    abstract fun highlights(): HighlightDao
    abstract fun watchSources(): WatchSourceDao
    abstract fun scanLedger(): ScanLedgerDao
    abstract fun summaries(): SummaryDao
    abstract fun summaryTemplates(): SummaryTemplateDao
    abstract fun moments(): MomentDao
    abstract fun recorderSessions(): RecorderSessionDao
    abstract fun transcriptEdits(): TranscriptEditDao
    abstract fun glossary(): GlossaryDao
    abstract fun askThreads(): AskThreadDao
    abstract fun polished(): PolishDao
    abstract fun collections(): CollectionDao
    abstract fun voiceProfiles(): VoiceProfileDao
    abstract fun voiceSamples(): VoiceSampleDao
    abstract fun speakerVoices(): SpeakerVoiceDao
    abstract fun correctionGuesses(): CorrectionGuessDao
    abstract fun termSuggestions(): TermSuggestionDao
    abstract fun diarizeJobs(): DiarizeJobDao

    companion object {
        /**
         * Users already have paid transcripts on device: never use a destructive fallback. Every schema change
         * needs an explicit [Migration] (statements in [DbMigrations], verified against `schemas/<n>.json`).
         */
        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "kirok.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) = DbGuards.ON_OPEN.forEach(db::execSQL)
                })
                .build()

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DbMigrations.V1_TO_V2.forEach(db::execSQL)
            }
        }

        const val ADD_ORIGIN = "ALTER TABLE speaker_aliases ADD COLUMN origin TEXT NOT NULL DEFAULT 'user'"
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) = db.execSQL(ADD_ORIGIN)
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DbMigrations.V2_TO_V3.forEach(db::execSQL)
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DbMigrationsV5.STATEMENTS.forEach(db::execSQL)
            }
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DbMigrationsV6.STATEMENTS.forEach(db::execSQL)
            }
        }

        val MIGRATION_6_7: Migration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DbMigrationsV7.STATEMENTS.forEach(db::execSQL)
            }
        }
    }
}

/** Plain SQL so the statements can be checked against the exported schema without Android (see MigrationSqlTest). */
object DbMigrations {
    /** Must equal `recordings_fts.createSql` in `schemas/.../2.json` (with the table name substituted). */
    const val FTS_V2_CREATE =
        "CREATE VIRTUAL TABLE IF NOT EXISTS `recordings_fts` USING FTS4(`displayName` TEXT NOT NULL, `title` TEXT, " +
            "`counterpart` TEXT, `transcriptText` TEXT, `summaryText` TEXT, `userNote` TEXT, tokenize=unicode61, content=`recordings`)"

    val V2_TO_V3: List<String> get() = DbMigrationsV3.STATEMENTS

    val V1_TO_V2: List<String> = listOf(
        "ALTER TABLE `recordings` ADD COLUMN `deletedAtMs` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `starred` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `recordings` ADD COLUMN `starredAtMs` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `userNote` TEXT",
        "ALTER TABLE `recordings` ADD COLUMN `titleEdited` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `recordings` ADD COLUMN `includeMindmap` INTEGER",
        "ALTER TABLE `recordings` ADD COLUMN `tags` TEXT",
        "CREATE INDEX IF NOT EXISTS `index_recordings_deletedAtMs` ON `recordings` (`deletedAtMs`)",
        "CREATE TABLE IF NOT EXISTS `ask_messages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `recordingId` INTEGER NOT NULL, " +
            "`role` TEXT NOT NULL, `text` TEXT NOT NULL, `citationsJson` TEXT, `provider` TEXT, `createdAtMs` INTEGER NOT NULL, " +
            "FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_ask_messages_recordingId` ON `ask_messages` (`recordingId`)",
        "CREATE TABLE IF NOT EXISTS `highlights` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `recordingId` INTEGER NOT NULL, " +
            "`startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `text` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, " +
            "FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_highlights_recordingId` ON `highlights` (`recordingId`)",
        // Note becomes searchable: rebuild the external-content FTS table with the new column.
        // (Room drops the FTS sync triggers before migrating and recreates them afterwards.)
        "DROP TABLE IF EXISTS `recordings_fts`",
        FTS_V2_CREATE,
        "INSERT INTO `recordings_fts`(`recordings_fts`) VALUES('rebuild')",
    )
}

/* V2_TO_V3 lives in DbMigrationsV3.kt */

object FtsQuery {
    /** Turns free user input into a safe FTS MATCH expression with prefix matching per token. */
    fun build(input: String): String? {
        val tokens = input.split(Regex("\\s+"))
            .map { it.replace(Regex("[\"*^():'\\-]"), "").trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        // The prefix star must be inside the quotes for FTS4 ("회의*" matches "회의를").
        return tokens.joinToString(" ") { "\"$it*\"" }
    }
}

/**
 * Database-level billing guard (review P1): one row per audio content. A second `recordings` insert with an
 * audio SHA that is already present (live or tombstone) is silently ignored (Room `@Insert` returns -1), so the same
 * audio can never be queued for a paid transcription twice, whatever path or race produced the second candidate.
 * A trigger (not a unique index) keeps the Room schema (`schemas/3.json`) unchanged; it is (re)created on every open.
 */
object DbGuards {
    const val UNIQUE_AUDIO_TRIGGER =
        "CREATE TRIGGER IF NOT EXISTS `recordings_unique_audio` BEFORE INSERT ON `recordings` " +
            "WHEN NEW.`audioSha256` IS NOT NULL AND EXISTS (SELECT 1 FROM `recordings` WHERE `audioSha256` = NEW.`audioSha256`) " +
            "BEGIN SELECT RAISE(IGNORE); END"
    val STATEMENTS = listOf(UNIQUE_AUDIO_TRIGGER)

    /**
     * Everything Room's onOpen (re)creates: [STATEMENTS] + the v0.4.0 backup change marks (BACKUP_PLAN §2.5) and the
     * v0.11.0 recall of automatic voice samples — aux tables and triggers outside the Room schema (schemas/…/7.json unchanged). Needs the full current schema.
     */
    val ON_OPEN = STATEMENTS + io.github.stopthinkingman.kirok.data.backup.BackupTables.STATEMENTS +
        io.github.stopthinkingman.kirok.voice.VoiceRecall.STATEMENTS + io.github.stopthinkingman.kirok.data.library.LibraryScan.STATEMENTS
}
