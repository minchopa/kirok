package io.github.stopthinkingman.kirok

import android.database.Cursor
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A row over the 2 MB of a real CursorWindow: the whole-row query fails on the device, the DAO's reads do not. */
@RunWith(AndroidJUnit4::class)
class BigRowDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun entity(id: Long, json: String, text: String) = RecordingEntity(
        id = id, mediaUri = "content://media/external/audio/media/$id", displayName = "big$id.m4a", relativePath = "Recordings/",
        mimeType = "audio/mp4", source = RecordingSource.VOICE, sizeBytes = 10, durationMs = 1000, dateAddedSec = 1, audioSha256 = "sha$id",
        state = RecordingState.TRANSCRIBED, transcriptJson = json, transcriptText = text, summaryJson = "{}", diarized = true,
    )

    @Test
    fun aRowOverTheCursorWindowIsStillReadable() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dao = db.recordings()
        val json = "{\"text\":\"" + "안녕하세요 😀 ".repeat(200_000) + "\"}"
        val text = "안녕하세요 반갑습니다 ".repeat(100_000)
        dao.insert(entity(1, json, text))

        // What the app did before.
        val whole: Result<RecordingEntity?> = runCatching { dao.wholeRow(1) }
        assertTrue("the fixture must not fit one window", whole.isFailure)

        val row = dao.get(1)!!
        assertEquals(json, row.transcriptJson)
        assertEquals(text, row.transcriptText)
        assertEquals("{}", row.summaryJson)
        assertEquals(row, dao.observe(1).first())
        assertEquals(row, dao.findByUri(row.mediaUri))
        assertEquals(row, dao.findBySha("sha1"))
        assertEquals(json, dao.recentDiarized(5).single().transcriptJson)
        assertEquals(1, dao.askable().size)
        assertEquals(listOf(1L), dao.inStates(listOf(RecordingState.TRANSCRIBED)).map { it.id })
        assertTrue(dao.allRows().single().hasTranscript)
        assertNotNull(BackupExporter.readRow(RoomBackupSql(db), 1))
        // Written back whole: nothing lost.
        dao.update(row.copy(userNote = "메모"))
        assertEquals(json, dao.get(1)!!.transcriptJson)
        dao.update(row.copy(deletedAtMs = 5))
        assertEquals(listOf(1L), dao.tombstones().map { it.id })
        db.close()
    }
}
