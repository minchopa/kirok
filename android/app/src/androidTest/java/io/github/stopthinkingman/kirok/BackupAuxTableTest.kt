package io.github.stopthinkingman.kirok

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.DbGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A-0 (BACKUP_PLAN §2.5): the backup aux tables and triggers created on every open (outside Room's schema) do not
 * disturb Room's open-time validation, the v1→v6 migrations, or Room's own writes (UPDATE OR ABORT / INSERT OR
 * REPLACE through a trigger). Run with `./gradlew connectedGithubDebugAndroidTest` on a device/emulator.
 */
@RunWith(AndroidJUnit4::class)
class BackupAuxTableTest {
    private val dbName = "backup-aux-test.db"
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    private fun open(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
        .addMigrations(
            AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
        )
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) = DbGuards.ON_OPEN.forEach(db::execSQL)
        })
        .build()

    @Test
    fun migratedDatabaseOpensTwiceWithAuxTablesAndRoomWritesAreMarked() {
        context.deleteDatabase(dbName)
        helper.createDatabase(dbName, 1).close()
        repeat(2) { round ->
            val room = open()
            val db = room.openHelper.writableDatabase
            db.query("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('backup_dirty', 'backup_meta')").use { it.moveToFirst(); assertEquals(2, it.getInt(0)) }
            if (round == 0) {
                db.execSQL(
                    "INSERT OR REPLACE INTO recordings (id, mediaUri, displayName, mimeType, source, sizeBytes, durationMs, dateAddedSec, state, autoEligible, " +
                        "summaryTemplate, todoCount, diarized, attempts, costMicros, createdAtMs, updatedAtMs, starred, titleEdited, transcriptRev, askExcluded) " +
                        "VALUES (1, 'content://media/external/audio/media/1', 'a.m4a', 'audio/mp4', 'VOICE', 1, 1, 1, 'DONE', 0, 'AUTO', 0, 0, 0, 0, 1, 1, 0, 0, 0, 0)",
                )
                db.execSQL("UPDATE OR ABORT recordings SET userNote = 'n' WHERE id = 1")
                db.query("SELECT COUNT(*) FROM backup_dirty WHERE recordingId = 1").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
            }
            db.query("SELECT COUNT(*) FROM recordings").use { it.moveToFirst(); assertTrue(it.getInt(0) >= 1) }
            room.close()
        }
        context.deleteDatabase(dbName)
    }
}
