package io.github.stopthinkingman.kirok

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.voice.VoiceStore
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Prints the distribution of voice scores for the limits of [io.github.stopthinkingman.kirok.voice.VoiceAutoLearn]
 * ([VoiceThresholdStats]). It reads a copy of the database, `files/measure/kirok.db`, read-only, and never the app's
 * own. Names are only compared with each other in memory. `-e source samples` uses the stored voice samples instead of
 * the named speakers of recordings (a restored backup has only those).
 */
@RunWith(AndroidJUnit4::class)
class VoiceThresholdMeasureTest {
    @Test fun measure() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val file = File(inst.targetContext.filesDir, "measure/kirok.db")
        assumeTrue("no database copy", file.isFile)
        val fromSamples = InstrumentationRegistry.getArguments().getString("source") == "samples"
        val voices = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { if (fromSamples) samples(it) else speakers(it) }
        assumeTrue("no named voices", voices.isNotEmpty())
        val out = VoiceThresholdStats.report(voices).joinToString("\n", prefix = "\n")
        inst.sendStatus(0, Bundle().apply { putString("stream", out) })
    }

    private fun speakers(db: SQLiteDatabase): List<VoiceThresholdStats.Voice> {
        val people = HashMap<String, Int>(); val recordings = HashMap<Long, Int>()
        return db.rawQuery(
            "SELECT a.alias, v.recordingId, v.modelId, v.channel, v.vector, v.speechMs, v.consistency, v.decision FROM speaker_voice v " +
                "JOIN speaker_aliases a ON a.recordingId = v.recordingId AND a.speaker = v.speaker " +
                "JOIN recordings r ON r.id = v.recordingId AND r.deletedAtMs IS NULL " +
                "WHERE a.origin = 'user' AND TRIM(a.alias) <> '' AND a.alias NOT LIKE '화자 %'", null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) if (c.getString(7) in VoiceThresholdStats.USABLE) add(VoiceThresholdStats.Voice(
                    people.getOrPut(c.getString(0).trim()) { people.size }, recordings.getOrPut(c.getLong(1)) { recordings.size },
                    c.getString(2), c.getString(3), vector(c.getBlob(4)), c.getLong(5), c.getDouble(6),
                ))
            }
        }
    }

    private fun vector(b: ByteArray) = VoiceStore.decodeVector(b, b.size / 4)

    /** Every confirmed sample counts as its own recording; its consistency is not known. */
    private fun samples(db: SQLiteDatabase): List<VoiceThresholdStats.Voice> {
        val people = HashMap<Long, Int>()
        return db.rawQuery("SELECT profileId, modelId, channel, vector, speechMs FROM voice_samples WHERE origin = 'user'", null).use { c ->
            buildList {
                while (c.moveToNext()) add(VoiceThresholdStats.Voice(
                    people.getOrPut(c.getLong(0)) { people.size }, size, c.getString(1), c.getString(2), vector(c.getBlob(3)), c.getLong(4), 1.0,
                ))
            }
        }
    }
}
