package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.diarize.TranscriptKey
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.voice.VoiceErase
import io.github.stopthinkingman.kirok.voice.VoiceBook
import io.github.stopthinkingman.kirok.voice.VoiceStore
import io.github.stopthinkingman.kirok.data.diarize.DiarizeApply
import io.github.stopthinkingman.kirok.data.diarize.DiarizeJobs
import io.github.stopthinkingman.kirok.data.diarize.DiarizeReason
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import org.junit.Assert.assertFalse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Speakers put into a stored transcript, next to everything the user may have stored for it. */
class DiarizeApplyTest {
    private val x = SeparationDb()
    @After fun close() = x.close()

    /** Speaker by word: utterance 0 = a a b b, utterance 1 = b, utterance 2 = a. */
    private val found = "aabbbbbbaaaa".map { it.toString() }

    private fun run(id: Long = 1, manual: Boolean = false): DiarizeJobs.Run {
        x.recording(id); x.queue(id)
        if (manual) x.jobs.request(id, x.job(id).transcriptKey!!)
        return x.jobs.claim(id)!!
    }
    private fun labels(id: Long = 1) = x.transcript(id).words.map { it.speaker }
    private fun eff(id: Long = 1) = EffectiveTranscript.build(x.transcript(id), TranscriptEditor.edits(x.db, id).values.toList())

    @Test fun speakersAreStoredAndNothingElseChanges() {
        val run = run()
        assertEquals(DiarizeApply.Result.Applied(2), x.apply.apply(run, found))
        val t = x.transcript(1)
        assertEquals(found.map { if (it == "a") "speaker_1" else "speaker_2" }, labels())
        assertEquals(x.plain.words, t.words.map { it.copy(speaker = null) })
        assertEquals(x.plain.text, t.text)
        assertEquals(listOf<Any?>(true, null, Transcript.BY_DEVICE), listOf(t.diarized, t.diarizeNote, t.diarizedBy))
        assertNull(t.colors)
        assertEquals(1L to 1L, x.rev(1) to x.db.count("SELECT diarized FROM recordings WHERE id = 1"))
        assertEquals(Triple("DONE", null, 1), x.job(1).let { Triple(it.state, it.reason, it.speakersRev) })
    }

    @Test fun numbersNeverMeetALabelThatIsInUse() {
        val run = run(manual = true)
        x.alias(1, "speaker_2", "가람")
        x.db.exec("INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, decision, createdAtMs) VALUES (1, 'speaker_4', 'm', x'00', 'mic', 1, 1, 'none', 1)")
        x.edit(1, 8, speaker = "speaker_3")
        x.apply.apply(run, found)
        assertEquals(setOf("speaker_5", "speaker_6"), labels().toSet())
        assertEquals("the user's speaker stays", "speaker_3", eff().last().speaker)
        assertEquals("가람", x.db.query("SELECT alias AS a FROM speaker_aliases WHERE recordingId = 1").single()["a"])
    }

    @Test fun aCorrectedUtteranceIsNotCutAndTheOriginalDoesNotComeBack() {
        val run = run()
        x.edit(1, 0, text = "고친 첫 발화")
        // One word of the first four is someone else's: the longest speaker takes the utterance.
        x.apply.apply(run, "abbbbbbbaaaa".map { it.toString() })
        assertEquals(1, labels().take(4).distinct().size)
        assertEquals(labels()[4], labels()[0])
        val e = eff()
        assertEquals("고친 첫 발화", e.first().text)
        assertEquals("original words are not shown behind the correction", 0, e.drop(1).count { "말1" in it.text.split(" ") })
    }

    @Test fun polishedTextAndDecidedGuessesKeepTheirUtteranceWhole() {
        val run = run()
        x.db.exec("INSERT INTO polished_utterances (recordingId, wordStart, text, sourceHash, createdAtMs) VALUES (1, 0, '정리', 'h', 1)")
        x.apply.apply(run, found)
        assertEquals(1, labels().take(4).distinct().size)

        val second = run(2)
        guess(2, "ACCEPTED", "glossary")
        x.apply.apply(second, found)
        assertEquals(1, labels(2).take(4).distinct().size)

        val third = run(3)
        guess(3, "PENDING", "glossary")
        x.apply.apply(third, found)
        assertEquals("the app's own open guesses do not count", 2, labels(3).take(4).distinct().size)
    }

    private fun guess(id: Long, status: String, source: String) {
        val cols = BackupTestDb.columns().getValue("correction_guesses")
        val v = linkedMapOf<String, Any?>("recordingId" to id, "wordStart" to 0, "fromText" to "말0", "toText" to "말", "nth" to 0,
            "source" to source, "status" to status, "createdAtMs" to 1, "updatedAtMs" to 1, "sourceHash" to "h", "utteranceHash" to "h", "textHash" to "h", "reason" to null)
        x.db.insert("correction_guesses", v.filterKeys { it in cols })
    }

    @Test fun userSpeakersStopTheAutomaticRunEvenWhenTheyCameMeanwhile() {
        val run = run()
        x.edit(1, 0, speaker = "speaker_1") // while the separation was running
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(run, found))
        assertEquals(List(12) { null }, labels())
        assertEquals(0L to "SKIPPED", x.rev(1) to x.job(1).state)

        val named = run(2)
        x.alias(2, "speaker_1", "가람")
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(named, found))
        val unnamed = run(3)
        x.alias(3, "speaker_1", "")
        assertTrue("an empty name is no name", x.apply.apply(unnamed, found) is DiarizeApply.Result.Applied)
        assertEquals(setOf("speaker_2", "speaker_3"), labels(3).toSet())
    }

    /** The user's own word may look like one of the app's numbers. Neither way of separating may drop it. */
    @Test fun aNameThatLooksLikeANumberIsStillTheUsers() {
        for ((i, name) in listOf("화자 A", "화자 1", "화자 가람", "화자").withIndex()) {
            val auto = 10L + i; val byCount = 20L + i
            val first = run(auto)
            x.alias(auto, "speaker_1", name)
            assertEquals(name, DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(first, found))
            val second = again(byCount)
            x.alias(byCount, "speaker_1", name)
            val before = x.transcript(byCount)
            assertEquals(name, DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(second, three))
            assertEquals(before, x.transcript(byCount))
            for (id in listOf(auto, byCount)) assertEquals(name, x.db.query("SELECT alias AS a FROM speaker_aliases WHERE recordingId = ?", listOf(id)).single()["a"])
        }
    }

    @Test fun theButtonKeepsUserSpeakersAndNames() {
        val run = run(manual = true)
        x.edit(1, 4, speaker = "speaker_1"); x.alias(1, "speaker_1", "가람")
        assertTrue(x.apply.apply(run, found) is DiarizeApply.Result.Applied)
        assertEquals("speaker_1", eff().first { it.wordStart == 4 }.speaker)
        assertEquals("nobody else gets the name", emptyList<Int>(), labels().withIndex().filter { it.value == "speaker_1" }.map { it.index })
    }

    @Test fun anotherTranscriptDropsTheResult() {
        val run = run()
        val moved = x.plain.copy(words = x.plain.words.map { it.copy(endMs = it.endMs + 1) })
        x.db.exec("UPDATE recordings SET transcriptJson = ? WHERE id = 1", listOf(x.json(moved)))
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.TRANSCRIPT_CHANGED), x.apply.apply(run, found))
        assertEquals(moved, x.transcript(1))
        assertEquals("SKIPPED" to "TRANSCRIPT_CHANGED", x.job(1).let { it.state to it.reason })
    }

    @Test fun aStaleRunOrADeletedRecordingWritesNothing() {
        val run = run()
        x.db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        assertEquals(DiarizeApply.Result.Stale, x.apply.apply(run, found))
        x.db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 1")
        x.queue(1)
        assertEquals(DiarizeApply.Result.Stale, x.apply.apply(run, found))
        x.jobs.release(run)
        x.jobs.claim(1)!!
        assertEquals("another run has started", DiarizeApply.Result.Stale, x.apply.apply(run, found))
        assertEquals(List(12) { null } to 0L, labels() to x.rev(1))
    }

    @Test fun noSpeakerAtAllIsAReason() {
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.NO_SPEAKERS), x.apply.apply(run(), List(12) { null }))
        assertNull(x.job(1).speakersRev)
    }

    @Test fun evidenceOfAStoredSummaryFollowsItsUtterance() {
        val run = run()
        val result = """{"title":"t","evidence":[{"path":"a","u":[1,2]}],"later":7}"""
        x.db.exec("UPDATE recordings SET summaryJson = ? WHERE id = 1", listOf(result))
        x.db.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, idempotencyKey, attempts, resultJson, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) VALUES (1, 'k', 'n', '', 'meeting', 'DONE', 'k', 0, ?, 0, 0, 1, 1, 1)", listOf(result))
        x.apply.apply(run, found)
        // Utterance 0 became two, so 1 and 2 are now 2 and 3.
        for (sql in listOf("SELECT summaryJson AS j FROM recordings WHERE id = 1", "SELECT resultJson AS j FROM summaries")) {
            assertEquals("""{"title":"t","evidence":[{"path":"a","u":[2,3]}],"later":7}""", x.db.query(sql).single()["j"])
        }
    }

    /** The order the app keeps: speakers first, then names and automatic samples. A sample of the old transcript goes. */
    @Test fun samplesOfTheOldTranscriptAreTakenBackAndNewOnesStay() {
        val run = run()
        fun sample(id: Long, speaker: String) {
            if (x.db.count("SELECT COUNT(*) FROM voice_profiles") == 0L) x.db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '가람', 0, 1, 1)")
            x.db.exec("INSERT INTO voice_samples (id, profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (?, 1, 'm', 1, x'00', 'mic', 1, 1, 'auto', 1, ?)", listOf(id, speaker))
        }
        sample(1, "speaker_1")
        x.apply.apply(run, found)
        assertEquals("made from the transcript before", 0L, x.db.count("SELECT COUNT(*) FROM voice_samples"))
        sample(2, "speaker_1")
        x.jobs.release(run); x.jobs.repair()
        x.db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 1")
        assertEquals("nothing after the apply touches the transcript", 1L, x.db.count("SELECT COUNT(*) FROM voice_samples"))
    }

    @Test fun theSearchIndexIsRefreshedWithTheTranscript() {
        val run = run()
        x.db.exec("INSERT INTO moments (recordingId, tMs, text, origin, createdAtMs) VALUES (1, 5, '고친견적서', 'PLAYBACK', 1)")
        x.db.exec("UPDATE recordings SET searchExtra = NULL WHERE id = 1")
        x.apply.apply(run, found)
        val extra = x.db.query("SELECT searchExtra AS e FROM recordings WHERE id = 1").single()["e"] as String?
        assertTrue("$extra", extra.orEmpty().contains("고친견적서"))
    }

    @Test fun aFailureInTheMiddleLeavesTheTranscriptAsItWas() {
        val run = run()
        x.db.exec("CREATE TRIGGER boom BEFORE UPDATE OF state ON diarize_jobs WHEN NEW.state = 'DONE' BEGIN SELECT RAISE(ABORT, 'boom'); END")
        assertTrue(runCatching { x.apply.apply(run, found) }.isFailure)
        assertEquals(List(12) { null } to 0L, labels() to x.rev(1))
        assertNotEquals("DONE", x.job(1).state)
    }

    @Test fun wordsWithoutTimesDoNotBreakTheKey() {
        val t = Transcript("a", listOf(TranscriptWord("a", 0, 0)))
        assertEquals(io.github.stopthinkingman.kirok.data.diarize.TranscriptKey.of(t), io.github.stopthinkingman.kirok.data.diarize.TranscriptKey.of(t.copy(text = "b", diarized = true)))
    }

    // ---- "다시 나누기"

    /** Separated as [found], then asked again for [people]. */
    private fun again(id: Long = 1, people: Int = 3): DiarizeJobs.Run {
        val first = run(id)
        x.apply.apply(first, found); x.jobs.release(first)
        assertTrue(x.jobs.requestAgain(id, x.job(id).transcriptKey!!, people))
        return x.jobs.claim(id)!!
    }
    private fun voice(id: Long, speaker: String) =
        x.db.exec("INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, decision, createdAtMs) VALUES (?, ?, 'm', x'0000803F', 'mic', 1, 1, 'auto', 1)", listOf(id, speaker))
    private fun sample(id: Long, speaker: String) {
        x.db.exec("INSERT OR IGNORE INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '가람', 0, 1, 1)")
        x.db.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin, sourceRecordingId, sourceSpeaker) VALUES (1, 'm', 1, x'0000803F', 'mic', 1, 1, 'auto', ?, ?)", listOf(id, speaker))
    }
    private fun left(id: Long = 1) = listOf("speaker_voice WHERE recordingId", "voice_samples WHERE sourceRecordingId", "speaker_aliases WHERE recordingId").map { x.db.count("SELECT COUNT(*) FROM $it = ?", id) }
    private val three = "aabbccbbaacc".map { it.toString() }

    @Test fun separatedAgainOldNamesVoicesAndSamplesGo() {
        val run = again()
        voice(1, "speaker_1"); sample(1, "speaker_1"); x.alias(1, "speaker_1", "가람", origin = "voice"); found(); x.alias(1, "speaker_2", "나리", origin = "ai")
        x.db.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin) VALUES (1, 'm', 1, x'000080BF', 'mic', 1, 1, 'user')")
        assertEquals("a name found by voice does not stand in the way", DiarizeApply.Result.Applied(3), x.apply.apply(run, three))
        assertEquals(listOf(0L, 0L, 0L), left())
        assertEquals("what the user confirmed stays", 1L, x.db.count("SELECT COUNT(*) FROM voice_samples WHERE origin = 'user'"))
        assertEquals("nobody inherits an old number", setOf("speaker_3", "speaker_4", "speaker_5"), labels().toSet())
        assertEquals("shown from 1 again", listOf("화자 1", "화자 2", "화자 3"), EffectiveTranscript.names(eff(), emptyMap()).values.toList())
        assertEquals("aabbbbbbaaaa → aabbccbbaacc: a and b keep their colors", mapOf("speaker_3" to 0, "speaker_4" to 1, "speaker_5" to 2), x.transcript(1).colors)
        assertEquals(listOf<Any?>("DONE", 2, 2L), listOf(x.job(1).state, x.job(1).speakersRev, x.rev(1)))
        assertEquals(1L, x.db.count("SELECT diarized FROM recordings WHERE id = 1"))
    }

    @Test fun namedOrAssignedMeanwhileTheResultIsDropped() {
        for ((id, act) in listOf<Pair<Long, () -> Unit>>(1L to { x.alias(1, "speaker_1", "가람") }, 2L to { x.edit(2, 0, speaker = "speaker_2") })) {
            val run = again(id)
            voice(id, "speaker_1"); sample(id, "speaker_1")
            val before = x.transcript(id); val rows = left(id)
            act()
            assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(run, three))
            assertEquals(before, x.transcript(id))
            assertEquals(rows.take(2), left(id).take(2))
            assertEquals(listOf<Any?>("SKIPPED", 1, 1L), listOf(x.job(id).state, x.job(id).speakersRev, x.rev(id)))
        }
    }

    @Test fun aSecondResultThatFailsLeavesEverything() {
        val run = again()
        voice(1, "speaker_1"); sample(1, "speaker_1"); x.alias(1, "speaker_1", "가람", origin = "voice"); found()
        val before = x.transcript(1)
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.NO_SPEAKERS), x.apply.apply(run, List(12) { null }))
        x.jobs.release(run)
        x.jobs.requestAgain(1, x.job(1).transcriptKey!!, 3)
        x.db.exec("CREATE TRIGGER boom BEFORE UPDATE OF state ON diarize_jobs WHEN NEW.state = 'DONE' BEGIN SELECT RAISE(ABORT, 'boom'); END")
        assertTrue(runCatching { x.apply.apply(x.jobs.claim(1)!!, three) }.isFailure)
        assertEquals(before, x.transcript(1))
        assertEquals(listOf(1L, 1L, 1L), left())
    }

    /** First "aabb|bbbb|aaaa" by pauses and speakers: utterances start at 0, 2, 4, 8. */
    @Test fun aCorrectionSurvivesWhenItsUtteranceIsJoined() {
        val run = again(people = 2)
        x.edit(1, 2, text = "고친 둘째")
        x.apply.apply(run, "aaaabbbbaaaa".map { it.toString() })
        assertEquals(listOf(0, 4, 8), eff().map { it.wordStart })
        assertEquals("no word is hidden and the correction stays", "말0 말1 고친 둘째", eff().first().text)
        assertEquals(listOf(0), TranscriptEditor.edits(x.db, 1).keys.toList())
    }

    @Test fun aCorrectedUtteranceTakesInWhatFollows() {
        val run = again(people = 2)
        x.edit(1, 0, text = "고친 첫째")
        x.apply.apply(run, "aaaabbbbaaaa".map { it.toString() })
        assertEquals("고친 첫째 말2 말3", eff().first().text)
    }

    @Test fun polishedTextFollowsWhenItIsWholeElseItIsMadeAgain() {
        val hash = io.github.stopthinkingman.kirok.data.guess.GuessRules::hash
        fun polish(ws: Int, of: String, text: String) = x.db.exec("INSERT INTO polished_utterances (recordingId, wordStart, text, sourceHash, createdAtMs) VALUES (1, ?, ?, ?, 1)", listOf(ws, text, hash(of)))
        val run = again()
        polish(0, "말0 말1", "하나."); polish(2, "말2 말3", "둘."); polish(4, "말4 말5 말6 말7", "셋."); polish(8, "말8 말9 말10 말11", "넷.")
        x.apply.apply(run, "aaaabbccaaaa".map { it.toString() })
        val rows = x.db.query("SELECT wordStart AS w, text AS t, sourceHash AS h FROM polished_utterances ORDER BY wordStart").map { Triple((it["w"] as Number).toInt(), it["t"], it["h"]) }
        assertEquals("joined; cut in two; untouched", listOf(Triple(0, "하나. 둘.", hash("말0 말1 말2 말3")), Triple(8, "넷.", hash("말8 말9 말10 말11"))), rows)
    }

    @Test fun decidedGuessesMoveAndOpenOnesOfAnotherTextGo() {
        val run = again(people = 2)
        fun guess(ws: Int, status: String, nth: Int) = x.db.insert("correction_guesses", mapOf("recordingId" to 1L, "wordStart" to ws, "fromText" to "말", "toText" to "맘", "nth" to nth,
            "source" to "ai", "status" to status, "createdAtMs" to 1, "sourceHash" to "h"))
        guess(2, "REJECTED", -1); guess(2, "PENDING", 0); guess(4, "PENDING", 0)
        x.apply.apply(run, "aaaabbbbaaaa".map { it.toString() })
        assertEquals(listOf(0 to "REJECTED", 4 to "PENDING"), x.db.query("SELECT wordStart AS w, status AS s FROM correction_guesses ORDER BY wordStart").map { (it["w"] as Number).toInt() to it["s"] })
    }

    @Test fun theSameGuessDecidedInBothPartsDoesNotStopTheResult() {
        val run = again(people = 2)
        for (ws in listOf(0, 2)) x.db.insert("correction_guesses", mapOf("recordingId" to 1L, "wordStart" to ws, "fromText" to "말", "toText" to "맘", "nth" to -1,
            "source" to "ai", "status" to "REJECTED", "createdAtMs" to 1, "sourceHash" to "h"))
        assertEquals(DiarizeApply.Result.Applied(2), x.apply.apply(run, "aaaabbbbaaaa".map { it.toString() }))
        assertEquals(1L, x.db.count("SELECT COUNT(*) FROM correction_guesses WHERE wordStart = 0 AND status = 'REJECTED'"))
        assertEquals(1L, x.db.count("SELECT COUNT(*) FROM correction_guesses"))
    }

    @Test fun evidenceFollowsIntoAJoinedUtterance() {
        val run = again(people = 2)
        x.db.exec("UPDATE recordings SET summaryJson = ? WHERE id = 1", listOf("""{"evidence":[{"path":"a","u":[0,1,2,3]}]}"""))
        x.apply.apply(run, "aaaabbbbaaaa".map { it.toString() })
        assertEquals("""{"evidence":[{"path":"a","u":[0,1,2]}]}""", x.db.query("SELECT summaryJson AS j FROM recordings WHERE id = 1").single()["j"])
    }

    /** The rest of what an automatic match leaves behind. */
    private fun found() {
        x.db.exec("UPDATE speaker_aliases SET profileId = 1 WHERE recordingId = 1 AND speaker = 'speaker_1'")
        x.db.exec("UPDATE speaker_voice SET decision = 'auto', matchedProfileId = 1, score = 0.8 WHERE recordingId = 1 AND speaker = 'speaker_1'")
    }

    // ---- whose name is it

    private val v = VoiceStore.encodeVector(floatArrayOf(1f, 0f))
    private fun user() = DiarizeApply.hasUserSpeakers(x.db, 1)
    /** What VoiceIdentifier leaves: a voice with its match, and for a sure one the name. */
    private fun matched(decision: String, profile: Boolean = true) {
        x.recording(1); x.db.exec("DELETE FROM speaker_aliases"); x.db.exec("DELETE FROM speaker_voice"); x.db.exec("DELETE FROM voice_samples"); x.db.exec("DELETE FROM voice_profiles")
        if (profile) {
            x.db.exec("INSERT INTO voice_profiles (id, name, isSelf, createdAtMs, updatedAtMs) VALUES (1, '가람', 0, 1, 1)")
            x.db.exec("INSERT INTO voice_samples (profileId, modelId, dim, vector, channel, speechMs, createdAtMs, origin) VALUES (1, 'm', 2, ?, 'mic', 9000, 1, 'user')", listOf(VoiceStore.encodeVector(floatArrayOf(0.8f, 0.6f))))
        }
        x.db.exec("INSERT INTO speaker_voice (recordingId, speaker, modelId, vector, channel, speechMs, consistency, decision, matchedProfileId, score, createdAtMs) VALUES (1, 'speaker_1', 'm', ?, 'mic', 9000, 1.0, ?, ?, ?, 1)",
            listOf(v, decision, if (decision == "none") null else 1L, if (decision == "none") null else 0.8))
        if (decision == "auto") x.db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin, profileId, byApp) VALUES (1, 'speaker_1', '가람', 'voice', 1, 1)")
    }
    private val book = VoiceBook(x.db, x.tx, { true }, { true }, SearchIndexer(x.db))
    private suspend fun save(name: String) {
        book.named(1, "speaker_1", name) { x.db.exec("INSERT INTO speaker_aliases (recordingId, speaker, alias, origin) VALUES (1, 'speaker_1', ?, 'user') ON CONFLICT(recordingId, speaker) DO UPDATE SET alias = excluded.alias, origin = 'user', profileId = NULL, byApp = 0", listOf(name)) }
        assertTrue("saved", user())
        assertTrue(book.register(1, "speaker_1", name, decision = "auto") != null)
    }
    private fun origin() = x.db.query("SELECT origin AS o FROM speaker_aliases WHERE recordingId = 1").single()["o"]

    @Test fun aNameIsTheUsersAlsoAfterItsVoiceIsLearned() = kotlinx.coroutines.runBlocking {
        matched("auto"); assertFalse("found by the app", user())
        assertEquals("marked in the speaker sheet", setOf("speaker_1"), DiarizeApply.foundByVoice(x.db, 1))
        matched("none", profile = false); save("나래")
        assertEquals("voice" to true, origin() to user())
        assertEquals("the user's own name is not", emptySet<String>(), DiarizeApply.foundByVoice(x.db, 1))
        matched("auto"); save("가람"); assertEquals("the same name confirmed", "voice" to true, origin() to user())
        x.db.exec("DELETE FROM voice_samples"); assertTrue("its sample made room for newer ones", user())
        matched("auto"); save("나래"); assertEquals("another name", "voice" to true, origin() to user())
        matched("auto"); x.db.exec("UPDATE speaker_aliases SET profileId = NULL"); assertTrue("without its profile it could not be found again", user())
        // Stored before v0.11.0, or restored from such a backup: found by the app or confirmed, nobody can tell.
        matched("auto"); x.db.exec("UPDATE speaker_aliases SET byApp = 0"); assertTrue("in doubt the user's", user())
        assertEquals(emptySet<String>(), DiarizeApply.foundByVoice(x.db, 1))
        matched("candidate"); assertFalse(user())
        assertTrue(book.accept(1, "speaker_1", 1, "m")); assertEquals("a guess accepted", "voice" to true, origin() to user())
        // Turned off afterwards: the name stays and nothing tells whose it is.
        VoiceErase.SQL.forEach(x.db::exec); assertTrue("in doubt", user())
        x.db.exec("UPDATE speaker_aliases SET origin = 'ai'"); assertFalse("a guess of the AI", user())
        x.db.exec("UPDATE speaker_aliases SET origin = 'user', alias = '화자 1'"); assertTrue("written by the user", user())
        x.db.exec("UPDATE speaker_aliases SET alias = ' '"); assertFalse("no name", user())
        x.edit(1, 0, text = "글"); assertFalse("a corrected word", user())
        x.edit(1, 4, speaker = "speaker_2"); assertTrue("an assigned speaker", user())
    }

    @Test fun aLearnedNameIsNotTakenAwayBySeparatingAgain() = kotlinx.coroutines.runBlocking {
        val old = x.plain.copy(words = x.plain.words.map { it.copy(speaker = "speaker_1") }, diarized = true, diarizedBy = Transcript.BY_DEVICE)
        matched("none", profile = false)
        x.db.exec("UPDATE recordings SET transcriptJson = ? WHERE id = 1", listOf(x.json(old)))
        assertTrue(x.jobs.requestAgain(1, TranscriptKey.of(old), 2))
        val run = x.jobs.claim(1)!!
        save("나래")
        assertEquals(DiarizeApply.Result.Dropped(DiarizeReason.HAS_NAMES), x.apply.apply(run, List(12) { if (it < 6) "a" else "b" }))
        assertEquals(old, x.transcript(1))
        assertEquals("나래", x.db.query("SELECT alias AS a FROM speaker_aliases").single()["a"])
    }
}
