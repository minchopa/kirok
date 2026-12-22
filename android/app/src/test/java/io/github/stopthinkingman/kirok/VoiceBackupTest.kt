package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.children
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupGlobals
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupTables
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import io.github.stopthinkingman.kirok.data.backup.UnitObject
import io.github.stopthinkingman.kirok.voice.VoiceModels
import io.github.stopthinkingman.kirok.voice.VoiceStore
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Voice profile/sample backup: opt-in global object, name merge, id remap and exclusion of derived speaker_voice. */
class VoiceBackupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val model = VoiceModels.DEFAULT_ID

    private val v1 = VoiceStore.encodeVector(floatArrayOf(0.5f, -0.5f, 0.5f, -0.5f))
    private val v2 = VoiceStore.encodeVector(floatArrayOf(0.1f, 0.2f, 0.3f, 0.9f))

    private fun source(withVoice: Boolean = true): BackupTestDb {
        val db = BackupTestDb()
        recording(db, 1)
        children(db, 1)
        if (withVoice) {
            db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '민수', 0, 1, 1)")
            db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (2, '나', 1, 1, 1)")
            db.exec(
                "INSERT INTO voice_samples (id, profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (1, 1, ?, 4, ?, 'mic', 6000, 1)",
                listOf(model, v1),
            )
            db.exec(
                "INSERT INTO voice_samples (id, profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (2, 2, ?, 4, ?, 'call', 9000, 2)",
                listOf(model, v2),
            )
            db.exec("UPDATE speaker_aliases SET profileId = 1 WHERE recordingId = 1 AND speaker = 'spk0'")
            db.exec(
                "INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, matchedProfileId, score, decision, createdAtMs) " +
                    "VALUES (1, 'spk0', ?, ?, 'mic', 6000, 0.9, 1, 0.8, 'auto', 1)",
                listOf(model, v1),
            )
        }
        return db
    }

    private fun export(db: BackupTestDb, includeVoice: Boolean): Pair<SnapshotManifest, ObjectStaging> {
        val stage = ObjectStaging(tmp.newFolder())
        val ex = BackupExporter(db, stage, { null }, emptyList(), includePhotos = false, includeVoice = includeVoice)
        val (units, globals) = BackupSnapshots.exportAll(ex, emptyMap())
        val m = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32), "test"), 1_700_000_000_000, ByteArray(4))
        return m to stage
    }

    private fun restore(dst: BackupTestDb, m: SnapshotManifest, stage: ObjectStaging): RestoreEngine.Result {
        val engine = RestoreEngine(dst, { sha -> stage.file(sha).takeIf(File::isFile)?.inputStream() }, tmp.newFolder())
        return engine.apply(m, RestoreEngine.Options())
    }

    @Test
    fun formatStays1WhileRoomSchemaIs6AndSpeakerVoiceIsExcluded() {
        assertEquals(1, BackupFormat.FORMAT)
        assertEquals(6, BackupFormat.ROOM_SCHEMA)
        assertFalse("speaker_voice" in BackupTables.UNIT_CHILDREN)
        assertTrue("speaker_voice" in BackupTables.EXCLUDED_TABLES)
        val src = source()
        val (m, stage) = export(src, includeVoice = true)
        val unitRef = m.units.first { !it.tombstone }
        val unit = BackupFormat.json.decodeFromString(
            UnitObject.serializer(), BackupFormat.gunzip(stage.file(unitRef.objectSha).inputStream()),
        )
        assertFalse("speaker_voice" in unit.children.keys)
        src.close()
    }

    @Test
    fun voiceIncludedRestoresProfilesSamplesAndRemapsAliasLink() {
        val src = source()
        val (m, stage) = export(src, includeVoice = true)
        assertNotNull(m.globals.voice)
        assertTrue(m.globals.voice!! in m.objectHashes())
        assertTrue(m.globals.all().contains(m.globals.voice))
        val dst = BackupTestDb()
        restore(dst, m, stage)
        val profiles = dst.query("SELECT id, name, isSelf FROM voice_profiles ORDER BY name").associate {
            (it["name"] as String) to ((it["id"] as Number).toLong() to (it["isSelf"] as Number).toLong())
        }
        assertEquals(setOf("나", "민수"), profiles.keys)
        assertEquals(1L, profiles.getValue("나").second)
        val samples = dst.query("SELECT * FROM voice_samples ORDER BY id")
        assertEquals(2, samples.size)
        val byProfile = samples.groupBy { (it["profileId"] as Number).toLong() }
        val munsu = profiles.getValue("민수").first
        val me = profiles.getValue("나").first
        assertArrayEquals(v1, byProfile.getValue(munsu).single()["vector"] as ByteArray)
        assertEquals("mic", byProfile.getValue(munsu).single()["channel"])
        assertArrayEquals(v2, byProfile.getValue(me).single()["vector"] as ByteArray)
        assertEquals("call", byProfile.getValue(me).single()["channel"])
        // speaker_aliases.profileId points at the restored profile id
        assertEquals(munsu, (dst.query("SELECT profileId FROM speaker_aliases WHERE speaker = 'spk0'").single()["profileId"] as Number).toLong())
        // speaker_voice is never restored
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM speaker_voice"))
        src.close(); dst.close()
    }

    @Test
    fun restoreMergesProfilesByNameAndDeduplicatesSamples() {
        val src = source()
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb()
        dst.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (5, '민수', 0, 1, 1)")
        dst.exec(
            "INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (5, ?, 4, ?, 'mic', 6000, 1)",
            listOf(model, v1),
        )
        restore(dst, m, stage)
        // Existing 민수 (id 5) is reused; same sample is not duplicated.
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM voice_profiles WHERE name = '민수' AND id = 5"))
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM voice_samples WHERE profileId = 5 AND modelId = ?", model))
        // The source's '나' profile was inserted too.
        assertEquals(2L, dst.count("SELECT COUNT(*) FROM voice_profiles"))
        assertEquals(5L, (dst.query("SELECT profileId FROM speaker_aliases WHERE speaker = 'spk0'").single()["profileId"] as Number).toLong())
        src.close(); dst.close()
    }

    @Test
    fun voiceOmittedRestoresNothingAndClearsAliasProfileLinks() {
        val src = source()
        val (m, stage) = export(src, includeVoice = false)
        assertNull(m.globals.voice)
        val dst = BackupTestDb()
        restore(dst, m, stage)
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM voice_profiles"))
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM voice_samples"))
        assertNull(dst.query("SELECT profileId FROM speaker_aliases WHERE speaker = 'spk0'").single()["profileId"])
        assertEquals("나", dst.query("SELECT alias FROM speaker_aliases WHERE speaker = 'spk0'").single()["alias"])
        assertEquals(0L, dst.count("SELECT COUNT(*) FROM speaker_voice"))
        src.close(); dst.close()
    }

    @Test
    fun emptyVoiceTablesProduceNoVoiceObject() {
        val src = source(withVoice = false)
        val stage = ObjectStaging(tmp.newFolder())
        val globals: BackupGlobals = BackupExporter(src, stage, { null }, emptyList(), includePhotos = false, includeVoice = true)
            .exportGlobals(emptyMap())
        assertNull(globals.voice)
        src.close()
    }
}
