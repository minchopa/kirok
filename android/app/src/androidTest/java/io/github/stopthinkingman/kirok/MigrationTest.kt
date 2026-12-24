package io.github.stopthinkingman.kirok

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-side Room validation of MIGRATION_1_2 and MIGRATION_2_3 (V3_PLAUD_PLAN.md §7.5).
 * Run with `./gradlew connectedDebugAndroidTest` on a device/emulator.
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    private val dbName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    private val insertSummarized =
        "INSERT INTO recordings (id, mediaUri, displayName, relativePath, mimeType, source, sizeBytes, durationMs, dateAddedSec, " +
            "audioSha256, state, autoEligible, type, summaryTemplate, summaryJson, summaryText, summaryFirstLine, todoCount, " +
            "transcriptText, diarized, attempts, costMicros, createdAtMs, updatedAtMs) VALUES " +
            "(1, 'content://media/external/audio/media/11', 'Voice 001.m4a', 'Recordings/Voice Recorder/', 'audio/mp4', 'VOICE', 10, 60000, 1700000000, " +
            "'sha1', 'DONE', 1, 'MEETING', 'AUTO', '{\"title\":\"t\",\"type\":\"MEETING\",\"summary\":\"s\"}', 's', 's', 0, 'x', 0, 0, 0, 1, 1)"

    @Test
    fun migrate2To3() {
        helper.createDatabase(dbName, 2).apply { execSQL(insertSummarized); close() }
        val db = helper.runMigrationsAndValidate(dbName, 3, true, AppDatabase.MIGRATION_2_3)
        db.query("SELECT templateKey, isPrimary FROM summaries WHERE recordingId = 1").use { c ->
            c.moveToFirst()
            assertEquals("builtin:meeting", c.getString(0))
            assertEquals(1, c.getInt(1))
        }
    }

    @Test
    fun migrate1To2To3() {
        helper.createDatabase(dbName, 1).apply { execSQL(insertSummarized); close() }
        helper.runMigrationsAndValidate(dbName, 3, true, AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
        // Room opens the migrated file with its own validation as well.
        val room = Room.databaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java, dbName)
            .addMigrations(
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
            ).build()
        room.openHelper.writableDatabase.query("SELECT COUNT(*) FROM summaries").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
        room.close()
    }

    @Test
    fun migrate4To5() {
        helper.createDatabase(dbName, 4).close()
        val db = helper.runMigrationsAndValidate(dbName, 5, true, AppDatabase.MIGRATION_4_5)
        db.query("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('voice_profiles', 'voice_samples', 'speaker_voice')").use {
            it.moveToFirst()
            assertEquals(3, it.getInt(0))
        }
        db.execSQL("INSERT INTO voice_profiles (name, isSelf, createdAtMs, updatedAtMs) VALUES ('나', 1, 1, 1)")
        db.execSQL(
            "INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) " +
                "VALUES (1, 'm', 1, X'00', 'mic', 1, 1)",
        )
        db.query("PRAGMA table_info(`speaker_aliases`)").use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(1) == "profileId") found = true
            assertEquals(true, found)
        }
        db.close()
    }

    @Test
    fun migrate5To6() {
        helper.createDatabase(dbName, 5).close()
        val db = helper.runMigrationsAndValidate(dbName, 6, true, AppDatabase.MIGRATION_5_6)
        db.query("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('correction_guesses', 'term_suggestions')").use {
            it.moveToFirst()
            assertEquals(2, it.getInt(0))
        }
        db.close()
    }

    @Test
    fun migrate6To7() {
        helper.createDatabase(dbName, 6).apply {
            execSQL("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '가람', 0, 1, 1)")
            execSQL("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (1, 'm', 1, X'00', 'mic', 1, 1)")
            close()
        }
        val db = helper.runMigrationsAndValidate(dbName, 7, true, AppDatabase.MIGRATION_6_7)
        db.query("SELECT origin, sourceRecordingId FROM voice_samples").use {
            it.moveToFirst()
            assertEquals("user", it.getString(0))
            assertEquals(true, it.isNull(1))
        }
        db.close()
    }
}
