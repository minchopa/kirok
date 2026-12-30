package io.github.stopthinkingman.kirok

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.voice.VoiceBook
import io.github.stopthinkingman.kirok.voice.VoiceErase
import io.github.stopthinkingman.kirok.voice.VoiceMessages
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.voice.VoiceTx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.sqrt

/** Voice samples on real SQLite: who may write them, how many stay, and when an automatic one is taken back (§C3, §C6). */
class VoiceBookTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db = BackupTestDb()
    private var enabled = true
    private var auto = true
    private var now = 1_000L
    private val book = VoiceBook(
        db,
        object : VoiceTx {
            override suspend fun <T> run(block: suspend () -> T): T {
                if (!db.c.autoCommit) return block()
                db.c.autoCommit = false
                try { return block().also { db.c.commit() } } catch (e: Throwable) { db.c.rollback(); throw e } finally { db.c.autoCommit = true }
            }
        },
        { enabled }, { enabled && auto }, SearchIndexer(db), { ++now },
    )

    @After fun close() = db.close()

    private val model = "campplus_zh_cn_16k_common"

    /** Unit vector with cosine [a] to axis 0 and [b] to axis 1; [salt] turns the rest so that two of them differ. */
    private fun vec(a: Double, b: Double = 0.0, salt: Int = 0): FloatArray {
        val rest = sqrt((1 - a * a - b * b).coerceAtLeast(0.0))
        return FloatArray(16).also { it[0] = a.toFloat(); it[1] = b.toFloat(); it[2 + salt] = rest.toFloat() }
    }

    private fun profile(id: Long, name: String, channel: String = "mic", v: FloatArray? = vec(1.0)) {
        db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (?, ?, 0, 1, 1)", listOf(id, name))
        if (v != null) sample(id, v, channel)
    }

    private fun sample(profileId: Long, v: FloatArray, channel: String = "mic", origin: String = "user", rid: Long? = null, speaker: String? = null) = db.exec(
        "INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (?, ?, 16, ?, ?, 9000, ?, ?, ?, ?)",
        listOf(profileId, model, VoiceStore.encodeVector(v), channel, ++now, origin, rid, speaker),
    )

    /** What identification stores for one speaker. */
    private fun voice(
        rid: Long, speaker: String, v: FloatArray, channel: String = "mic", decision: String = "auto", matched: Long? = 1L,
        speechMs: Long = 12_000, consistency: Double = 0.9, alias: String? = "가람",
    ) {
        if (db.count("SELECT COUNT(*) FROM recordings WHERE id = ?", rid) == 0L) recording(db, rid)
        db.exec(
            "INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, matchedProfileId, score, decision, createdAtMs) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0.9, ?, 1)",
            listOf(rid, speaker, model, VoiceStore.encodeVector(v), channel, speechMs, consistency, matched, decision),
        )
        if (alias != null) db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId, byApp) VALUES (?, ?, ?, 'voice', ?, 1)", listOf(rid, speaker, alias, matched))
    }

    private fun count(origin: String, profileId: Long = 1L) = db.count("SELECT COUNT(*) FROM voice_samples WHERE origin = ? AND profileId = ?", origin, profileId)
    private fun all() = db.count("SELECT COUNT(*) FROM voice_samples")
    private fun learn(rid: Long, speaker: String = "A", profileId: Long = 1L, segments: Int = 2) = runBlocking { book.learnAuto(rid, speaker, profileId, segments) }

    /** One confirmed and one automatic sample, taken from speaker A of recording 1. */
    private fun learned() {
        profile(1, "가람")
        voice(1, "A", vec(0.93))
        assertTrue(learn(1))
        assertEquals(listOf(1L, 1L), listOf(count("user"), count("auto")))
    }

    /** "내 목소리로 등록", then another name while the voice was being computed. */
    @Test fun theVoiceOfANameThatWasChangedMeanwhileIsNotStored() = runBlocking {
        voice(1, "A", vec(1.0), decision = "none", matched = null, alias = null)
        db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin) VALUES (1, 'A', '다온', 'user')")
        assertNull(book.register(1, "A", "나", isSelf = true, saved = true))
        assertEquals("다온", db.query("SELECT alias FROM speaker_aliases").single()["alias"]); assertEquals(0L, all()); assertEquals(0L, db.count("SELECT COUNT(*) FROM voice_profiles"))
        assertNotNull(book.register(1, "A", "다온", saved = true)); assertEquals(1L, all())
    }

    /** P1: turned off and on, or the voice deleted, while this one was being computed. */
    @Test fun aRequestThatWasTakenBackStoresNothing() = runBlocking {
        voice(1, "A", vec(1.0), decision = "none", matched = null, alias = null)
        db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin) VALUES (1, 'A', '다온', 'user')")
        var asked = 0
        assertNull(book.register(1, "A", "다온", saved = true) { asked++; assertFalse("inside the transaction", db.c.autoCommit); false })
        assertEquals(listOf(1L, 0L, 0L), listOf(asked.toLong(), all(), db.count("SELECT COUNT(*) FROM voice_profiles")))
        assertNotNull(book.register(1, "A", "다온", saved = true) { true })
        profile(5, "가람")
        voice(2, "A", vec(0.95), matched = 5)
        assertFalse(book.learnAuto(2, "A", 5, 2) { false })
        assertEquals(0L, count("auto", 5))
    }

    /** A name found by voice in v0.10.1: nobody wrote down that it was the app's, so it counts as the user's. Its voice does not. */
    @Test fun aNameOfUnknownOriginConfirmsNoVoice() = runBlocking {
        profile(1, "가람")
        voice(1, "A", vec(0.95)) // everything else about it would do
        db.exec("UPDATE speaker_aliases SET byApp = 0")
        assertTrue(io.github.stopthinkingman.kirok.data.diarize.DiarizeApply.namedByUser(db, 1))
        assertFalse(book.learnAuto(1, "A", 1, 5))
        assertEquals("neither confirmed nor added", listOf(1L, 0L), listOf(count("user"), count("auto")))
        // The same voice under a name the app has just given.
        db.exec("UPDATE speaker_aliases SET byApp = 1")
        assertTrue(book.learnAuto(1, "A", 1, 5))
        assertEquals(listOf(1L, 1L), listOf(count("user"), count("auto")))
    }

    // ---- when a sample is added on its own

    @Test fun aSureMatchAddsOneSampleWithItsSource() {
        learned()
        val r = db.query("SELECT sourceRecordingId, sourceSpeaker, channel, speechMs FROM voice_samples WHERE origin = 'auto'").single()
        assertEquals(listOf<Any?>(1L, "A", "mic", 12_000L), r.values.toList())
    }

    @Test fun bothSidesOfEveryLimit() {
        profile(1, "가람")
        profile(2, "나래", v = vec(0.6, 0.8))
        var rid = 10L
        fun tried(v: FloatArray, speechMs: Long = 10_000, consistency: Double = 0.60): Boolean {
            voice(++rid, "A", v, speechMs = speechMs, consistency = consistency)
            return learn(rid).also { db.exec("DELETE FROM voice_samples WHERE origin = 'auto'") }
        }
        assertTrue(tried(vec(0.9001))); assertFalse(tried(vec(0.8999)))
        // The second is at 0.6 * 0.92 + 0.8 * b: 0.77 for b = 0.2725.
        assertTrue("margin", tried(vec(0.92, 0.2724))); assertFalse("margin", tried(vec(0.92, 0.2726)))
        assertFalse("speech", tried(vec(0.93), speechMs = 9_999))
        assertFalse("consistency", tried(vec(0.93), consistency = 0.5999))
    }

    /** Only one segment: its consistency is always 1.0. The name stays and the user may still confirm it. */
    @Test fun aSingleSegmentIsNotLearnedUntilTheUserConfirmsIt() {
        profile(1, "가람")
        voice(1, "A", vec(0.95), consistency = 1.0)
        assertFalse(learn(1, segments = 1)); assertFalse(learn(1, segments = 0))
        assertEquals(1L, db.count("SELECT COUNT(*) FROM speaker_aliases WHERE origin = 'voice' AND alias = '가람'"))
        assertNotNull(runBlocking { book.register(1, "A", "가람") })
        assertEquals(listOf(2L, 0L), listOf(count("user"), count("auto")))
    }

    @Test fun onlyConfirmedSamplesVouch() {
        profile(1, "가람")
        // An automatic sample right next to the new voice must not lift a score of 0.70 over the bar.
        recording(db, 5)
        sample(1, vec(0.70, salt = 1), origin = "auto", rid = 5, speaker = "A")
        voice(1, "A", vec(0.70, 0.02, salt = 1))
        assertFalse(learn(1))
        // Automatic samples of someone else do not narrow the margin either: confirmed samples only, both ways.
        profile(2, "나래", v = null)
        sample(2, vec(0.93, salt = 2), origin = "auto", rid = 5, speaker = "B")
        voice(2, "A", vec(0.93, 0.01, salt = 2))
        assertTrue(learn(2))
    }

    @Test fun theChannelNeedsAConfirmedSampleOfItsOwn() {
        profile(1, "가람", channel = "call")
        voice(1, "A", vec(0.99), channel = "mic")
        assertFalse(learn(1))
        sample(1, vec(1.0), "mic")
        assertTrue(learn(1))
    }

    /** A call: the very same voice is not added on its own, but it is as soon as the user confirms the name. */
    @Test fun aCallIsAddedOnlyWhenTheUserConfirmsTheName() {
        profile(1, "가람", channel = "call")
        voice(1, "A", vec(1.0), channel = "call", speechMs = 40_000, consistency = 1.0)
        assertFalse("score 1.0", learn(1, segments = 5))
        voice(2, "A", vec(0.97), channel = "call", speechMs = 40_000, consistency = 1.0)
        assertFalse(learn(2, segments = 5))
        assertEquals(listOf(1L, 0L), listOf(count("user"), count("auto")))
        assertNotNull(runBlocking { book.register(2, "A", "가람") })
        assertEquals(listOf(2L, 0L), listOf(count("user"), count("auto")))
        assertEquals(2L, db.count("SELECT COUNT(*) FROM voice_samples WHERE channel = 'call' AND origin = 'user'"))
    }

    @Test fun candidatesUnreliableVoicesAndOtherProfilesAreLeftOut() {
        profile(1, "가람"); profile(2, "나래", v = vec(0.0, 1.0))
        voice(1, "A", vec(0.93), decision = "candidate")
        voice(2, "A", vec(0.93), decision = "unreliable")
        voice(3, "A", vec(0.93), matched = 2)
        voice(4, "A", vec(0.93), alias = null)
        for (rid in 1L..4L) assertFalse("recording $rid", learn(rid))
        assertEquals(2L, all())
    }

    @Test fun noProfileIsEverCreated() {
        voice(1, "A", vec(0.93), matched = null, alias = null)
        assertFalse(learn(1))
        assertFalse(learn(1, profileId = 77))
        assertEquals(0L, db.count("SELECT COUNT(*) FROM voice_profiles"))
    }

    @Test fun nothingIsAddedOnceTheTranscriptOrTheRecordingChanged() {
        profile(1, "가람"); voice(1, "A", vec(0.93))
        assertFalse(runBlocking { book.learnAuto(1, "A", 1, 2) { false } })
        db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        assertFalse(learn(1))
        assertEquals(0L, count("auto"))
    }

    @Test fun oneAutomaticSamplePerProfileAndRecordingAndNoDuplicates() {
        learned()
        voice(1, "B", vec(0.93, salt = 4))
        assertFalse(learn(1, "B"))
        voice(2, "A", vec(0.93)) // the same clip once more
        assertFalse(learn(2))
        assertEquals(1L, count("auto"))
    }

    // ---- caps

    @Test fun atMostThreeAndTheOldestAutomaticOneMakesRoom() {
        profile(1, "가람")
        for (rid in 1L..5L) { voice(rid, "A", vec(0.93, salt = rid.toInt())); assertTrue(learn(rid)) }
        assertEquals(1L, count("user"))
        assertEquals(listOf(3L, 4L, 5L), db.query("SELECT sourceRecordingId AS r FROM voice_samples WHERE origin = 'auto' ORDER BY r").map { it["r"] })
    }

    @Test fun anAutomaticSampleNeverPushesOutAConfirmedOne() {
        profile(1, "가람")
        for (i in 1..6) sample(1, vec(0.95, salt = i))
        val confirmed = db.query("SELECT id FROM voice_samples WHERE origin = 'user' ORDER BY id")
        assertEquals(7, confirmed.size)
        for (rid in 1L..3L) { voice(rid, "A", vec(0.93, salt = rid.toInt())); assertTrue(learn(rid)) }
        assertEquals(1L, count("auto"))
        assertEquals(confirmed, db.query("SELECT id FROM voice_samples WHERE origin = 'user' ORDER BY id"))
        // Full of confirmed samples: no room for an automatic one.
        sample(1, vec(0.95, salt = 8)); VoiceBook.trim(db, 1)
        assertEquals(listOf(8L, 0L), listOf(count("user"), count("auto")))
        voice(9, "A", vec(0.93, salt = 9))
        assertFalse(learn(9))
        assertEquals(8L, count("user"))
    }

    @Test fun aNewConfirmedSampleTakesThePlaceOfAnAutomaticOneFirst() = runBlocking {
        profile(1, "가람")
        for (i in 1..4) sample(1, vec(0.95, salt = i))
        for (rid in 1L..3L) { voice(rid, "A", vec(0.93, salt = rid.toInt())); assertTrue(learn(rid)) }
        assertEquals(8L, all())
        assertNotNull(book.enroll("가람", false, model, vec(0.5, salt = 12), "mic", 6_000))
        assertEquals(listOf(6L, 2L), listOf(count("user"), count("auto")))
    }

    // ---- taking an automatic sample back

    private fun recalled(name: String, change: () -> Unit) {
        change()
        assertEquals("$name: automatic", 0L, count("auto"))
        assertEquals("$name: confirmed", 1L, count("user"))
    }

    @Test fun anotherNameTakesItBack() { learned(); recalled("rename") { db.exec("UPDATE speaker_aliases SET alias = '나래', origin = 'user', profileId = NULL WHERE recordingId = 1") } }
    @Test fun clearingTheNameTakesItBack() { learned(); recalled("clear") { db.exec("DELETE FROM speaker_aliases WHERE recordingId = 1 AND speaker = 'A'") } }
    @Test fun deletingTheRecordingTakesItBackAtOnce() { learned(); recalled("undo window") { db.exec("UPDATE recordings SET deletedAtMs = 9 WHERE id = 1") } }
    @Test fun removingTheRowTakesItBack() { learned(); recalled("row") { db.exec("DELETE FROM recordings WHERE id = 1") } }
    @Test fun aNewTranscriptTakesItBack() { learned(); recalled("transcript") { db.exec("UPDATE recordings SET transcriptJson = '{}' WHERE id = 1") } }

    @Test fun mergingTheSpeakerWithAnotherTakesItBack() {
        learned()
        voice(1, "B", vec(0.0, 0.0, salt = 5), decision = "none", matched = null, alias = null)
        recalled("merge") { runBlocking { for (sp in listOf("A", "B")) book.named(1, sp, "다온") { setAlias(sp, "다온") } } }
    }

    @Test fun everythingElseLeavesIt() {
        learned()
        voice(2, "A", vec(0.0, 0.5), decision = "none", matched = null)
        db.exec("UPDATE speaker_aliases SET alias = '가람이' WHERE profileId = 1") // the profile was renamed
        db.exec("UPDATE speaker_aliases SET alias = '다온', origin = 'user', profileId = NULL WHERE recordingId = 2")
        db.exec("UPDATE recordings SET deletedAtMs = 9 WHERE id = 2")
        db.exec("UPDATE recordings SET transcriptJson = transcriptJson, title = '새 제목', transcriptRev = transcriptRev + 1 WHERE id = 1")
        assertEquals(1L, count("auto"))
    }

    @Test fun aFailedCorrectionTakesNothingBack() {
        learned()
        runCatching { runBlocking { book.named(1, "A", "나래") { setAlias("A", "나래"); throw IllegalStateException("disk") } } }
        assertEquals(1L, count("auto"))
    }

    @Test fun movingAnUtteranceAwayTakesBackTheVoiceComputedWithIt() = runBlocking {
        val t = Transcript("a b", listOf(TranscriptWord("a", 0, 5_000, "A"), TranscriptWord("b", 6_000, 9_000, "B")), diarized = true)
        recording(db, 1)
        db.exec("UPDATE recordings SET transcriptJson = ? WHERE id = 1", listOf(Json.encodeToString(Transcript.serializer(), t)))
        learned()
        val editor = TranscriptEditor(db, { ++now })
        editor.setText(1, 0, "다른 글")
        editor.setSpeaker(1, listOf(1), "A") // A gains one: its voice did not contain it
        assertEquals(1L, count("auto"))
        // Assigning an utterance keeps who the speaker is (§C3-5).
        assertEquals(listOf<Any?>("가람", "voice", 1L), db.query("SELECT alias, origin, profileId FROM speaker_aliases WHERE speaker = 'A'").single().values.toList())
        assertEquals("nothing taken from A yet", "auto", db.query("SELECT decision FROM speaker_voice WHERE speaker = 'A'").single()["decision"])
        editor.setSpeaker(1, listOf(0), "B")
        assertEquals(0L, count("auto"))
        assertEquals("the voice was computed with what moved away", "unreliable", db.query("SELECT decision FROM speaker_voice WHERE speaker = 'A'").single()["decision"])
        assertNull("so it is not stored under a name as it is", runBlocking { book.register(1, "A", "라온") })
        assertEquals(listOf<Any?>("", "user", null), db.query("SELECT alias, origin, profileId FROM speaker_aliases WHERE speaker = 'B'").single().values.toList())
    }

    @Test fun automaticSamplesGoWithTheConfirmedOneTheyRestOn() {
        learned()
        db.exec("DELETE FROM voice_samples WHERE origin = 'user'")
        sample(1, vec(1.0), "call")
        book.dropUnfounded(1)
        assertEquals(listOf(1L, 0L), listOf(count("user"), count("auto")))
    }

    @Test fun clearingAutomaticSamplesKeepsConfirmedOnes() = runBlocking {
        learned()
        book.clearAuto(1)
        assertEquals(listOf(1L, 0L), listOf(count("user"), count("auto")))
    }

    // ---- confirming it

    private fun setAlias(speaker: String, name: String) = db.exec(
        "INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId) VALUES (1, ?, ?, 'user', NULL) " +
            "ON CONFLICT(recordingId, speaker) DO UPDATE SET alias = excluded.alias, origin = 'user', profileId = NULL",
        listOf(speaker, name),
    )

    @Test fun savingTheSameNameConfirmsTheSample() = runBlocking {
        learned()
        book.named(1, "A", "가람") { setAlias("A", "가람") }
        assertEquals(listOf(2L, 0L), listOf(count("user"), count("auto")))
        assertNotNull(book.register(1, "A", "가람", decision = "auto"))
        assertEquals("no second copy", 2L, all())
        // Confirmed: it no longer follows the recording.
        db.exec("DELETE FROM recordings WHERE id = 1")
        assertEquals(2L, count("user"))
    }

    @Test fun namingTheSameVoiceElsewhereConfirmsTheAutomaticCopy() = runBlocking {
        learned()
        voice(2, "A", vec(0.93), decision = "none", matched = null, alias = null)
        assertNotNull(book.register(2, "A", "가람"))
        assertEquals(listOf(2L, 0L), listOf(count("user"), count("auto")))
    }

    // ---- candidates (§C3-2)

    @Test fun acceptingACandidateAddsOneSampleOfItsChannel() = runBlocking {
        profile(1, "가람", channel = "mic")
        voice(1, "A", vec(0.6), channel = "call", decision = "candidate", alias = null)
        assertTrue(book.accept(1, "A", 1, model))
        assertEquals(1L, db.count("SELECT COUNT(*) FROM voice_samples WHERE origin = 'user' AND channel = 'call'"))
        assertEquals(2L, count("user"))
        assertEquals(listOf<Any?>("가람", "voice", 1L), db.query("SELECT alias, origin, profileId FROM speaker_aliases").single().values.toList())
        assertEquals("auto", db.query("SELECT decision FROM speaker_voice").single()["decision"])
        assertTrue(book.accept(1, "A", 1, model))
        assertEquals("tapped twice", 2L, count("user"))
    }

    @Test fun acceptingWithAnotherModelOrAnUnreliableVoiceSavesOnlyTheName() = runBlocking {
        profile(1, "가람")
        voice(1, "A", vec(0.6), decision = "candidate", alias = null)
        voice(2, "A", vec(0.6), decision = "unreliable", alias = null)
        assertTrue(book.accept(1, "A", 1, "another-model"))
        assertTrue(book.accept(2, "A", 1, model))
        assertEquals(1L, count("user"))
        assertEquals(2L, db.count("SELECT COUNT(*) FROM speaker_aliases WHERE alias = '가람'"))
    }

    // ---- the switches

    @Test fun theAutomaticSwitchStopsOnlyAutomaticSamples() = runBlocking {
        profile(1, "가람"); voice(1, "A", vec(0.93))
        auto = false
        assertFalse(learn(1))
        assertEquals(0L, count("auto"))
        assertNotNull(book.register(1, "A", "가람"))
        assertEquals(2L, count("user"))
    }

    @Test fun nothingIsStoredByAnyPathWhileOff() = runBlocking {
        profile(1, "가람"); voice(1, "A", vec(0.93), decision = "candidate")
        voice(2, "A", vec(0.93, salt = 3))
        enabled = false
        val before = db.query("SELECT * FROM voice_samples").size to db.count("SELECT COUNT(*) FROM voice_profiles")
        assertNull(book.enroll("다온", false, model, vec(0.4), "mic", 6_000))
        assertNull(book.register(1, "A", "다온"))
        assertFalse(book.accept(1, "A", 1, model))
        assertFalse(book.learnAuto(2, "A", 1, 2))
        assertEquals(before, db.query("SELECT * FROM voice_samples").size to db.count("SELECT COUNT(*) FROM voice_profiles"))
    }

    /** Fingerprints turned on in v0.10.1: that text did not say that voices are added on their own. */
    @Test fun afterAnUpdateNothingIsAddedUntilTheNewTextIsAgreedTo() = runBlocking {
        val file = File(tmp.root, "u.preferences_pb")
        var scope = CoroutineScope(Dispatchers.IO)
        suspend fun start(): SettingsRepository {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.let { it.cancel(); it.join() }
            scope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.Job())
            return SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, PlainCipher()) {}
        }
        scope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.Job())
        PreferenceDataStoreFactory.create(scope = scope) { file }.updateData { p ->
            p.toMutablePreferences().apply { this[androidx.datastore.preferences.core.booleanPreferencesKey("voice_id_enabled")] = true }
        }
        profile(1, "가람")
        voice(1, "A", vec(0.93)); voice(2, "A", vec(0.94)); voice(3, "A", vec(0.95), decision = "candidate", alias = null)
        fun real(repo: SettingsRepository) = VoiceBook(
            db, object : VoiceTx { override suspend fun <T> run(block: suspend () -> T): T = block() },
            { repo.current().voiceIdEnabled }, { repo.current().let { it.voiceIdEnabled && it.voiceAutoLearn } }, SearchIndexer(db),
        )
        repeat(2) { // and after another start
            val repo = start()
            assertEquals(listOf(true, false, false), repo.current().let { listOf(it.voiceIdEnabled, it.voiceAutoLearn, it.voiceAutoAgreed) })
            assertNotNull(VoiceMessages.autoOffer(repo.current()))
            assertFalse(real(repo).learnAuto(1, "A", 1, 2)); assertEquals(0L, count("auto"))
        }
        // Not through the switch alone, nor the settings of a backup, nor a failed erase that puts the switch back.
        start().let { repo ->
            repo.setVoiceAutoLearn(true)
            repo.turnVoiceOn(agreed = false)
            repo.applyRestored(mapOf("voice_auto_learn" to kotlinx.serialization.json.JsonPrimitive(true), "v110_voice_auto_agreed" to kotlinx.serialization.json.JsonPrimitive(true))) { it }
            assertFalse(repo.current().voiceAutoLearn); assertFalse(real(repo).learnAuto(1, "A", 1, 2))
            // Voices the user confirmed are recognized and confirmed as before.
            assertTrue(real(repo).accept(3, "A", 1, model)); assertEquals(2L, count("user"))
            repo.turnVoiceOn(agreed = true)
        }
        start().let { repo ->
            assertTrue(repo.current().voiceAutoLearn); assertNull(VoiceMessages.autoOffer(repo.current()))
            assertTrue(real(repo).learnAuto(1, "A", 1, 2))
            repo.setVoiceAutoLearn(false); assertFalse(real(repo).learnAuto(2, "A", 1, 2))
        }
        scope.cancel()
    }

    /** The real settings store and the real erase: whatever was computed before the switch finds it off. */
    @Test fun turningOffErasesAutomaticSamplesAndALateWriteStoresNothing() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val repo = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, PlainCipher()) {}
        repo.turnVoiceOn(agreed = true)
        assertTrue("on by default once fingerprints are on", repo.current().voiceAutoLearn)
        learned()
        val real = VoiceBook(
            db, object : VoiceTx { override suspend fun <T> run(block: suspend () -> T): T = block() },
            { repo.current().voiceIdEnabled }, { repo.current().voiceAutoLearn }, SearchIndexer(db),
        )
        assertTrue(VoiceErase.turnOff({ db.tx { VoiceErase.SQL.forEach(db::exec) } }) { if (it) repo.turnVoiceOn(agreed = true) else repo.turnVoiceOff() })
        assertEquals(0L, all())
        voice(3, "A", vec(0.93), matched = null, alias = null) // the extraction that was running
        assertNull(real.register(3, "A", "가람"))
        assertNull(real.enroll("가람", false, model, vec(0.93), "mic", 6_000))
        assertFalse(real.learnAuto(3, "A", 1, 2))
        assertEquals(0L, all() + db.count("SELECT COUNT(*) FROM voice_profiles"))
        scope.cancel()
    }

    /** An imported file may be a call nobody marked as one. The user may still confirm its voice. */
    @Test fun aFileFromElsewhereAddsNothingOnItsOwn() {
        profile(1, "가람")
        for ((rid, source) in listOf(1L to "IMPORTED", 2L to "CALL", 3L to "RECORDED")) {
            voice(rid, "A", vec(0.93, rid / 100.0), channel = "mic")
            db.exec("UPDATE recordings SET source = ? WHERE id = ?", listOf(source, rid))
        }
        assertFalse(learn(1)); assertFalse(learn(2)); assertTrue(learn(3))
    }
}
