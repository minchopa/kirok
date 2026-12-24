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
    fun formatStays1WhileRoomSchemaIs7AndSpeakerVoiceIsExcluded() {
        assertEquals(1, BackupFormat.FORMAT)
        assertEquals(7, BackupFormat.ROOM_SCHEMA)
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

    // ---- whose profile is it (a name alone does not tell)

    /** Unit vector with cosine [a] to axis 0. */
    private fun vec(a: Double, axis: Int = 1) = VoiceStore.encodeVector(FloatArray(4).also { it[0] = a.toFloat(); it[axis] = kotlin.math.sqrt(1 - a * a).toFloat() })
    private fun person(db: BackupTestDb, id: Long, name: String, uid: String, v: ByteArray?, channel: String = "mic", self: Boolean = false, model: String = this.model) {
        db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs, uid) VALUES (?, ?, ?, 1, 1, ?)", listOf(id, name, if (self) 1 else 0, uid))
        if (v != null) sample(db, id, v, channel, model)
    }
    private fun sample(db: BackupTestDb, profile: Long, v: ByteArray, channel: String = "mic", model: String = this.model) =
        db.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (?, ?, 4, ?, ?, 6000, 1)", listOf(profile, model, v, channel))
    private fun names(db: BackupTestDb) = db.query("SELECT name FROM voice_profiles ORDER BY name").map { it["name"] }
    private fun rows(db: BackupTestDb, profile: Long) = db.query("SELECT id, hex(vector) AS v, channel, origin, speechMs FROM voice_samples WHERE profileId = ? ORDER BY id", listOf(profile))

    /** As v0.10.1 wrote it: no identity, no origins. */
    private fun older(m: SnapshotManifest, stage: ObjectStaging): SnapshotManifest {
        val o = BackupFormat.json.decodeFromString(io.github.stopthinkingman.kirok.data.backup.VoiceObject.serializer(), voiceObject(m, stage))
        val text = kotlinx.serialization.json.buildJsonObject {
            put("kind", kotlinx.serialization.json.JsonPrimitive("voice"))
            put("profiles", kotlinx.serialization.json.JsonArray(o.profiles.map { kotlinx.serialization.json.JsonObject(it - "uid") }))
            put("samples", kotlinx.serialization.json.JsonArray(o.samples.map { s -> kotlinx.serialization.json.JsonObject(s - "origin" - "sourceRecordingId" - "sourceSpeaker") }))
        }
        return m.copy(globals = m.globals.copy(voice = stage.put(BackupFormat.gzip(text.toString())).first))
    }

    /** A recording with speaker spk0 named and linked to profile 1 of [src]. */
    private fun linked(src: BackupTestDb, name: String) { recording(src, 1); children(src, 1); src.exec("UPDATE speaker_aliases SET alias = ?, origin = 'voice', profileId = 1 WHERE recordingId = 1 AND speaker = 'spk0'", listOf(name)) }

    @Test
    fun aNamesakeGetsAProfileOfTheirOwn() {
        for (old in listOf(false, true)) {
            val src = BackupTestDb(); person(src, 1, "가람", "b".repeat(32), vec(0.6)); linked(src, "가람")
            var (m, stage) = export(src, includeVoice = true)
            if (old) m = older(m, stage)
            val dst = BackupTestDb(); person(dst, 5, "가람", "a".repeat(32), vec(1.0))
            val before = rows(dst, 5)
            restore(dst, m, stage)
            assertEquals("old=$old", listOf("가람", "가람 (2)"), names(dst))
            assertEquals("the voice of this phone is as it was", before, rows(dst, 5))
            val other = dst.count("SELECT id FROM voice_profiles WHERE name = '가람 (2)'")
            assertEquals("the restored speaker is the other person", other, dst.count("SELECT profileId FROM speaker_aliases WHERE speaker = 'spk0'"))
            // What decides on automatic samples sees two people: a voice like the other's is not added to this one's.
            fun confirmed() = dst.query("SELECT * FROM voice_samples WHERE origin = 'user'").groupBy { (it["profileId"] as Number).toLong() }.map { (id, r) ->
                io.github.stopthinkingman.kirok.voice.VoiceMatcher.Profile(id, "", samples = r.map { io.github.stopthinkingman.kirok.voice.VoiceMatcher.Sample(model, "mic", VoiceStore.decodeVector(it["vector"] as ByteArray, 4)) }) }
            fun learns(v: ByteArray, id: Long) = io.github.stopthinkingman.kirok.voice.VoiceAutoLearn.eligible(VoiceStore.decodeVector(v, 4), model, "mic", 20_000, 0.9, 3, id, confirmed())
            assertFalse(learns(vec(0.6), 5)); assertTrue(learns(vec(0.6), other)); assertTrue(learns(vec(1.0), 5))
            // Again: nobody new.
            repeat(2) { restore(dst, m.copy(snapshotId = m.snapshotId), stage) }
            assertEquals("old=$old", listOf("가람", "가람 (2)"), names(dst)); assertEquals(before, rows(dst, 5))
            src.close(); dst.close()
        }
    }

    @Test
    fun theBackupOfThisPhoneAddsNobody() {
        for (old in listOf(false, true)) {
            val db = BackupTestDb()
            person(db, 1, "가람", "a".repeat(32), vec(1.0)); person(db, 2, "나", "c".repeat(32), vec(0.3, 2), self = true); person(db, 3, "나래", "d".repeat(32), vec(0.1, 3), channel = "call")
            linked(db, "가람")
            var (m, stage) = export(db, includeVoice = true)
            if (old) m = older(m, stage)
            // More was added since, and one voice is confirmed by newer samples only.
            sample(db, 1, vec(0.8)); sample(db, 2, vec(0.35, 2)); sample(db, 3, vec(0.2, 3), "call")
            db.exec("DELETE FROM voice_samples WHERE profileId = 2 AND id = (SELECT MIN(id) FROM voice_samples WHERE profileId = 2)")
            val count = db.count("SELECT COUNT(*) FROM voice_samples")
            restore(db, m, stage)
            assertEquals("old=$old", listOf("가람", "나", "나래"), names(db))
            assertEquals("the one deleted since comes back", count + 1, db.count("SELECT COUNT(*) FROM voice_samples"))
            assertEquals(1L, db.count("SELECT COUNT(*) FROM voice_profiles WHERE isSelf = 1"))
            db.close()
        }
    }

    @Test
    fun aRenamedProfileIsFoundByItsIdentity() {
        val src = BackupTestDb(); person(src, 1, "가람", "a".repeat(32), vec(1.0)); linked(src, "가람")
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb(); person(dst, 5, "가람이", "a".repeat(32), null); person(dst, 6, "가람", "e".repeat(32), vec(1.0))
        restore(dst, m, stage)
        assertEquals(listOf("가람", "가람이"), names(dst))
        assertEquals(5L, dst.count("SELECT profileId FROM speaker_aliases WHERE speaker = 'spk0'"))
        src.close(); dst.close()
    }

    @Test
    fun whatCannotBeComparedIsNotTheSame() {
        fun after(v: ByteArray?, channel: String = "mic", model: String = this.model): List<Any?> {
            val src = BackupTestDb(); person(src, 1, "가람", "b".repeat(32), v, channel, model = model); linked(src, "가람")
            val (m, stage) = export(src, includeVoice = true)
            val dst = BackupTestDb(); person(dst, 5, "가람", "a".repeat(32), vec(1.0))
            restore(dst, m, stage)
            return names(dst).also { assertEquals(1, rows(dst, 5).size.coerceAtMost(1)); src.close(); dst.close() }
        }
        val two = listOf<Any?>("가람", "가람 (2)")
        assertEquals("sure", listOf<Any?>("가람"), after(vec(0.9001))); assertEquals("just below", two, after(vec(0.8999)))
        assertEquals("another model", two, after(vec(1.0), model = "other"))
        assertEquals("a call is never sure", two, after(vec(0.95), "call")); assertEquals("the same clip", listOf<Any?>("가람"), after(vec(1.0), "call"))
        assertEquals("a name without a voice adds nothing", listOf<Any?>("가람"), after(null))
    }

    /** Left out on purpose, and said so: how many, why, and that the names in the recordings stay (they do). */
    @Test
    fun aNamesakeWithoutAConfirmedVoiceIsLeftOutAndTold() {
        val src = BackupTestDb()
        person(src, 1, "가람", "b".repeat(32), null); person(src, 2, "나래", "c".repeat(32), null); person(src, 3, "다온", "d".repeat(32), null)
        linked(src, "가람")
        // Only a voice that the app added by itself: nothing confirmed.
        src.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (1, ?, 4, ?, 'mic', 12000, 3, 'auto', 1, 'spk0')", listOf(model, vec(0.7)))
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb(); person(dst, 5, "가람", "a".repeat(32), vec(1.0)); sample(dst, 5, vec(0.95), "call"); person(dst, 6, "나래", "e".repeat(32), vec(0.2, 2))
        fun mine() = dst.query("SELECT * FROM voice_profiles WHERE id IN (5, 6) ORDER BY id").map { it.toString() } to (rows(dst, 5) + rows(dst, 6))
        val before = mine()
        repeat(2) { time ->
            val r = restore(dst, m, stage)
            assertEquals("time $time", 2, r.skippedVoices)
            assertEquals("같은 이름의 프로필이 있고 확인된 목소리가 없어 음성 지문은 복원하지 않았습니다. 화자 이름은 그대로입니다 (프로필 2개)", r.voiceNote)
            assertEquals("time $time", listOf("가람", "나래", "다온"), names(dst))
            assertEquals("time $time", before, mine())
            assertEquals(3L, dst.count("SELECT COUNT(*) FROM voice_samples"))
            // The recording still says who spoke; it only is no longer tied to a voice.
            assertEquals(listOf("가람" to null), dst.query("SELECT alias, profileId FROM speaker_aliases WHERE speaker = 'spk0'").map { it["alias"] to it["profileId"] })
        }
        src.close(); dst.close()
    }

    @Test
    fun nothingIsToldWhenNoVoiceWasLeftOut() {
        val src = source(); val (m, stage) = export(src, includeVoice = true)
        val (without, objects) = export(src, includeVoice = false)
        val dst = BackupTestDb()
        for (r in listOf(restore(dst, m, stage), restore(dst, m, stage), restore(BackupTestDb(), without, objects))) { assertEquals(0, r.skippedVoices); assertNull(r.voiceNote) }
        src.close(); dst.close()
    }

    @Test
    fun theOwnerOfAnotherPhoneIsNotTheOwnerHere() {
        val src = BackupTestDb(); person(src, 1, "나", "b".repeat(32), vec(0.2), self = true); linked(src, "나")
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb(); person(dst, 5, "나", "a".repeat(32), vec(1.0), self = true)
        restore(dst, m, stage)
        assertEquals(listOf(5L), dst.query("SELECT id FROM voice_profiles WHERE isSelf = 1").map { (it["id"] as Number).toLong() })
        assertEquals(listOf("나", "나 (2)"), names(dst))
        src.close(); dst.close()
    }

    @Test
    fun longNamesAndTakenNumbersStayApart() {
        val long = "가".repeat(30)
        val merge = io.github.stopthinkingman.kirok.data.backup.VoiceMerge
        assertEquals("가".repeat(26) + " (2)", merge.freeName(long, setOf(long)))
        assertEquals("가람 (3)", merge.freeName("가람", setOf("가람", "가람 (2)")))
        fun p(id: Long, name: String) = io.github.stopthinkingman.kirok.data.backup.VoiceMerge.Profile(id, "", name, listOf(io.github.stopthinkingman.kirok.data.backup.VoiceMerge.Voice(model, "mic", floatArrayOf(1f, 0f))))
        assertEquals("found again under its number", 7L, merge.match(p(1, long), listOf(p(7, "가".repeat(26) + " (2)")))?.id)
        assertNull("another name is another person", merge.match(p(1, "가람"), listOf(p(7, "나래"), p(8, "가람이"))))
    }

    /** The same clip, added on its own here and confirmed by the user in the backup (a sample of the app may be taken back or dropped). */
    @Test
    fun aVoiceConfirmedInTheBackupIsConfirmedHere() {
        val src = BackupTestDb(); person(src, 1, "가람", "a".repeat(32), vec(1.0)); sample(src, 1, vec(0.95)); linked(src, "가람")
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb(); person(dst, 5, "가람", "a".repeat(32), vec(1.0)); recording(dst, 9, sha = BackupSamples.sha(9))
        dst.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId, byApp) VALUES (9, 'A', '가람', 'voice', 5, 1)")
        dst.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (5, ?, 4, ?, 'mic', 12000, 2, 'auto', 9, 'A')", listOf(model, vec(0.95)))
        restore(dst, m, stage)
        assertEquals(listOf("user" to null, "user" to null), dst.query("SELECT origin, sourceRecordingId AS r FROM voice_samples WHERE profileId = 5").map { it["origin"] to it["r"] })
        // And never the other way round.
        val (back, objects) = export(dst, includeVoice = true)
        restore(src, back, objects)
        assertEquals(0L, src.count("SELECT COUNT(*) FROM voice_samples WHERE origin = 'auto'"))
        src.close(); dst.close()
    }

    // ---- automatic samples (v0.11.0)

    private val v3 = VoiceStore.encodeVector(floatArrayOf(0.9f, 0.1f, 0.1f, 0.1f))

    /** [source] plus an automatic sample of 민수 from speaker spk0 of recording 1. */
    private fun sourceWithAuto(): BackupTestDb = source().apply {
        exec("UPDATE speaker_aliases SET alias = '민수', origin = 'voice', profileId = 1 WHERE recordingId = 1 AND speaker = 'spk0'")
        exec(
            "INSERT INTO voice_samples (id, profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (3, 1, ?, 4, ?, 'mic', 12000, 3, 'auto', 1, 'spk0')",
            listOf(model, v3),
        )
    }

    private fun voiceObject(m: SnapshotManifest, stage: ObjectStaging) = BackupFormat.gunzip(stage.file(m.globals.voice!!).inputStream())
    private fun autos(db: BackupTestDb) = db.query("SELECT sourceRecordingId, sourceSpeaker, profileId FROM voice_samples WHERE origin = 'auto'")

    @Test
    fun anAutomaticSampleFollowsItsRecordingToTheNewId() {
        val (m, stage) = export(sourceWithAuto(), includeVoice = true)
        val dst = BackupTestDb()
        recording(dst, 1, sha = BackupSamples.sha(99)) // id 1 is taken by another recording
        restore(dst, m, stage)
        val rid = dst.count("SELECT id FROM recordings WHERE audioSha256 = ?", BackupSamples.sha(1))
        assertTrue(rid != 1L)
        assertEquals(listOf(rid, "spk0", dst.count("SELECT id FROM voice_profiles WHERE name = '민수'")), autos(dst).single().values.toList())
        assertEquals(2L, dst.count("SELECT COUNT(*) FROM voice_samples WHERE origin = 'user' AND sourceRecordingId IS NULL"))
        // It can still be taken back, and only through its own recording.
        dst.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        assertEquals(1, autos(dst).size)
        dst.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = ?", listOf(rid))
        assertEquals(0, autos(dst).size)
        dst.close()
    }

    @Test
    fun anAutomaticSampleWithoutItsSourceIsLeftOut() {
        val changes = mapOf<String, (BackupTestDb) -> Unit>(
            "the name there is the user's" to { d -> recording(d, 7, sha = BackupSamples.sha(1)); d.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin) VALUES (7, 'spk0', '다온', 'user')") },
            "deleted there" to { d -> recording(d, 7, sha = BackupSamples.sha(1), deleted = 5) },
        )
        for ((why, prepare) in changes) {
            val (m, stage) = export(sourceWithAuto(), includeVoice = true)
            val dst = BackupTestDb().also(prepare)
            restore(dst, m, stage)
            assertEquals(why, 0, autos(dst).size)
            assertEquals(why, 2L, dst.count("SELECT COUNT(*) FROM voice_samples"))
            dst.close()
        }
    }

    /** v0.10.1 reads `samples` as confirmed voices and ignores keys it does not know, columns included. */
    @Test
    fun v0101FindsOnlyConfirmedSamplesInANewBackup() {
        @kotlinx.serialization.Serializable
        class V0101(val profiles: List<kotlinx.serialization.json.JsonObject> = emptyList(), val samples: List<kotlinx.serialization.json.JsonObject> = emptyList())
        val (m, stage) = export(sourceWithAuto(), includeVoice = true)
        assertEquals("readable by format 1 readers", 1, m.minReaderFormat)
        val read = BackupFormat.json.decodeFromString(V0101.serializer(), voiceObject(m, stage))
        assertEquals(2, read.profiles.size)
        assertEquals(listOf("\"user\"", "\"user\""), read.samples.map { it["origin"].toString() })
        // Its insert keeps the columns of schema 6 only; all of those are present.
        val v6 = BackupTestDb.columns(6).getValue("voice_samples").toSet()
        assertTrue(read.samples.all { it.keys.containsAll(v6) })
    }

    @Test
    fun aBackupOfAnOlderVersionIsReadAsConfirmed() {
        val (m, stage) = export(source(), includeVoice = true)
        val o = BackupFormat.json.decodeFromString(io.github.stopthinkingman.kirok.data.backup.VoiceObject.serializer(), voiceObject(m, stage))
        val older = kotlinx.serialization.json.buildJsonObject {
            put("kind", kotlinx.serialization.json.JsonPrimitive("voice"))
            put("profiles", kotlinx.serialization.json.JsonArray(o.profiles))
            put("samples", kotlinx.serialization.json.JsonArray(o.samples.map { s -> kotlinx.serialization.json.JsonObject(s - "origin" - "sourceRecordingId" - "sourceSpeaker") }))
        }
        val sha = stage.put(BackupFormat.gzip(older.toString())).first
        val dst = BackupTestDb()
        restore(dst, m.copy(globals = m.globals.copy(voice = sha)), stage)
        assertEquals(2L, dst.count("SELECT COUNT(*) FROM voice_samples WHERE origin = 'user' AND sourceRecordingId IS NULL AND sourceSpeaker IS NULL"))
        dst.close()
    }

    @Test
    fun restoringKeepsBothCaps() {
        val src = sourceWithAuto()
        for (i in 1..9) src.exec(
            "INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs) VALUES (1, ?, 4, ?, 'mic', 6000, ?)",
            listOf(model, VoiceStore.encodeVector(floatArrayOf(i.toFloat(), 1f, 0f, 0f)), 10 + i),
        )
        val (m, stage) = export(src, includeVoice = true)
        val dst = BackupTestDb()
        restore(dst, m, stage)
        assertEquals(8L, dst.count("SELECT COUNT(*) FROM voice_samples s JOIN voice_profiles p ON p.id = s.profileId WHERE p.name = '민수' AND s.origin = 'user'"))
        assertEquals("no room beside eight confirmed ones", 0, autos(dst).size)
        dst.close()
    }
}
