package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity
import io.github.stopthinkingman.kirok.data.db.TombstoneTables
import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The guess lifecycle against real SQLite (sqlite-jdbc) through the same [TranscriptEditor] the app uses.
 * Transcript and glossary are made up: "벨로라" (a product), "노을빛소리" (a team).
 */
class GuessStoreDbTest {
    private lateinit var db: BackupTestDb
    private lateinit var store: GuessStore
    private var now = 1_000L

    private fun w(t: String, s: Long, sp: String) = TranscriptWord(t, s, s + 400, sp)

    /** u0 (ws 0, A) / u1 (ws 5, B) / u2 (ws 11, A). */
    private val transcript = Transcript(
        "벨로나 출시 일정은 다음 주입니다 밸로라 말고 벨로나 쪽이요 벨로나 노을빛소리 팀과 빛소리 회의",
        listOf(
            w("벨로나", 0, "A"), w("출시", 500, "A"), w("일정은", 1000, "A"), w("다음", 1500, "A"), w("주입니다", 2000, "A"),
            w("밸로라", 2500, "B"), w("말고", 3000, "B"), w("벨로나", 3500, "B"), w("쪽이요", 4000, "B"), w("벨로나", 4500, "B"), w("회의는", 5000, "B"),
            w("노을빛소리", 5500, "A"), w("팀과", 6000, "A"), w("빛소리", 6500, "A"), w("회의", 7000, "A"),
        ),
        diarized = true,
    )
    private val transcriptJson = Json.encodeToString(Transcript.serializer(), transcript)

    @Before fun setUp() {
        db = BackupTestDb()
        store = GuessStore(db, { now++ })
        BackupSamples.recording(db, 1)
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ? WHERE id = 1", listOf(transcriptJson, transcript.text))
        glossary("벨로라", "벨로나\n밸로라")
        glossary("노을빛소리", "빛소리")
    }

    @After fun tearDown() = db.close()

    private fun glossary(term: String, misheard: String?) =
        db.exec("INSERT INTO glossary_terms (term, misheard, pinned, createdAtMs) VALUES (?, ?, 0, 1)", listOf(term, misheard))

    private fun rows(status: String? = null): List<CorrectionGuessEntity> =
        db.query("SELECT * FROM correction_guesses WHERE recordingId = 1 ORDER BY wordStart, id").map { GuessStore.row(it) }
            .filter { status == null || it.status == status }

    private fun pending() = rows(CorrectionGuessEntity.STATUS_PENDING)
    private fun key(g: CorrectionGuessEntity) = listOf(g.wordStart, g.fromText, g.toText, g.nth)
    private fun rev() = db.count("SELECT transcriptRev FROM recordings WHERE id = 1")
    private fun text() = db.query("SELECT transcriptText FROM recordings WHERE id = 1").single()["transcriptText"] as String
    private fun json() = db.query("SELECT transcriptJson FROM recordings WHERE id = 1").single()["transcriptJson"] as String
    private fun eff() = EffectiveTranscript.build(transcript, TranscriptEditor.edits(db, 1).values.toList())
    private fun visible() = GuessStore.visible(pending(), eff())
    private fun origin(ws: Int) = db.query("SELECT origin FROM transcript_edits WHERE recordingId = 1 AND wordStart = ?", listOf(ws)).singleOrNull()?.get("origin")

    @Test fun refreshMakesGuessesIdempotentlyAndRejectedOnesStayRejected() = runBlocking {
        store.refreshGlossary(1)
        assertEquals(
            listOf(
                listOf(0, "벨로나", "벨로라", 0),
                listOf(5, "밸로라", "벨로라", 0), listOf(5, "벨로나", "벨로라", 0), listOf(5, "벨로나", "벨로라", 1),
                listOf(11, "빛소리", "노을빛소리", 1), // the 빛소리 inside 노을빛소리 is not proposed
            ),
            pending().map(::key).sortedWith(compareBy({ it[0] as Int }, { it[1] as String }, { it[3] as Int })),
        )
        assertEquals(5, visible().size)
        val ids = pending().map { it.id }
        store.refreshGlossary(1)
        store.refreshGlossary(1, setOf(0, 5))
        assertEquals("idempotent: same rows, same ids", ids, pending().map { it.id })
        val u0 = pending().single { it.wordStart == 0 }
        store.reject(1, listOf(u0.id))
        store.refreshGlossary(1)
        assertTrue(pending().none { it.wordStart == 0 })
        assertEquals(CorrectionGuessEntity.STATUS_REJECTED, rows().single { it.id == u0.id }.status)
    }

    @Test fun rejectAThenAcceptBInTheSameUtterance() = runBlocking {
        store.refreshGlossary(1)
        val a = pending().single { it.wordStart == 5 && it.fromText == "밸로라" }
        store.reject(1, listOf(a.id))
        val b = pending().single { it.wordStart == 5 && it.fromText == "벨로나" && it.nth == 0 }
        assertEquals(1, store.accept(1, listOf(b.id)).count)
        assertEquals("밸로라 말고 벨로라 쪽이요 벨로나 회의는", eff().single { it.wordStart == 5 }.text)
        val u1 = pending().filter { it.wordStart == 5 }
        // A is never proposed again; the second 벨로나 is regenerated for the new text (now nth 0) and still shows.
        assertEquals(listOf(listOf(5, "벨로나", "벨로라", 0)), u1.map(::key))
        assertEquals(1, visible().count { it.wordStart == 5 })
        assertEquals(CorrectionGuessEntity.STATUS_ACCEPTED, rows().single { it.id == b.id }.status)
        // Accepting the regenerated one too: decided rows never collide on the unique index.
        assertEquals(1, store.accept(1, u1.map { it.id }).count)
        assertEquals("밸로라 말고 벨로라 쪽이요 벨로라 회의는", eff().single { it.wordStart == 5 }.text)
        assertEquals(2, rows(CorrectionGuessEntity.STATUS_ACCEPTED).count { it.wordStart == 5 })
        assertTrue(pending().none { it.wordStart == 5 })
    }

    @Test fun acceptThenRevertRejectsAndRestoresTheOriginal() = runBlocking {
        store.refreshGlossary(1)
        val g = pending().single { it.wordStart == 0 }
        store.accept(1, listOf(g.id)).count
        assertEquals("벨로라 출시 일정은 다음 주입니다", eff()[0].text)
        assertEquals("glossary", origin(0))
        store.editor.revert(1, 0)
        assertEquals("벨로나 출시 일정은 다음 주입니다", eff()[0].text)
        assertFalse(eff()[0].textEdited)
        assertEquals(CorrectionGuessEntity.STATUS_REJECTED, rows().single { it.id == g.id }.status)
        store.refreshGlossary(1)
        assertTrue("a reverted guess is not asked again", pending().none { it.wordStart == 0 })
    }

    @Test fun userEditThatIntroducesAMisheardWordGetsANewGuess() = runBlocking {
        store.refreshGlossary(1)
        store.editor.setText(1, 11, "노을빛소리 팀과 밸로라 회의")
        val u2 = pending().filter { it.wordStart == 11 }
        assertEquals(listOf(listOf(11, "밸로라", "벨로라", 0)), u2.map(::key))
        assertEquals(GuessRules.hash("노을빛소리 팀과 밸로라 회의"), u2.single().sourceHash)
        assertEquals(1, visible().count { it.wordStart == 11 })
    }

    @Test fun speakerOnlyChangeLeavesGuessesAlone() = runBlocking {
        store.refreshGlossary(1)
        val before = rows()
        store.editor.setSpeaker(1, listOf(0), "B")
        assertEquals(before, rows())
        assertEquals(5, visible().size)
    }

    @Test fun acceptManyIsOneRevisionAndLeavesTheOriginalBytes() = runBlocking {
        store.refreshGlossary(1)
        val rev0 = rev()
        val text0 = text()
        val json0 = json().toByteArray()
        assertEquals("pending guesses never touch transcriptText", transcript.text, text0)
        val ids = pending().filter { it.wordStart == 0 || it.wordStart == 5 }.map { it.id }
        assertEquals(4, store.accept(1, ids).count)
        assertEquals(rev0 + 1, rev())
        assertEquals("glossary", origin(0))
        assertEquals("glossary", origin(5))
        assertArrayEquals(json0, json().toByteArray())
        assertNotEquals(text0, text())
        assertTrue(text().contains("벨로라 출시"))
        assertEquals("벨로라 말고 벨로라 쪽이요 벨로라 회의는", eff().single { it.wordStart == 5 }.text)
    }

    @Test fun rejectChangesNothingInTheTranscript() = runBlocking {
        store.refreshGlossary(1)
        val rev0 = rev()
        val text0 = text()
        store.reject(1, pending().map { it.id })
        assertEquals(rev0, rev())
        assertEquals(text0, text())
        assertTrue(pending().isEmpty())
        assertTrue(TranscriptEditor.edits(db, 1).isEmpty())
    }

    @Test fun userEditOfAnAcceptedUtteranceMakesItAUserEdit() = runBlocking {
        store.refreshGlossary(1)
        val g = pending().single { it.wordStart == 0 }
        store.accept(1, listOf(g.id)).count
        store.editor.setSpeaker(1, listOf(0), "B")
        assertEquals("a speaker change keeps the origin", "glossary", origin(0))
        store.editor.setText(1, 0, "벨로라 출시 일정은 다다음 주입니다")
        assertEquals("user", origin(0))
        assertEquals(CorrectionGuessEntity.STATUS_REJECTED, rows().single { it.id == g.id }.status)
    }

    @Test fun findAndReplaceRegeneratesAndIsAUserEdit() = runBlocking {
        store.refreshGlossary(1)
        assertEquals(2, store.editor.replaceAll(1, "벨로나", "벨로라"))
        assertEquals("user", origin(0))
        assertEquals(listOf(listOf(5, "밸로라", "벨로라", 0)), pending().filter { it.wordStart in setOf(0, 5) }.map(::key))
    }

    @Test fun staleGuessIsNeitherShownNorApplied() = runBlocking {
        store.refreshGlossary(1)
        val g = pending().single { it.wordStart == 0 }
        // Text changed behind the store's back (no hook): the row's hash no longer matches.
        db.exec("INSERT INTO transcript_edits (recordingId, wordStart, text, updatedAtMs, origin) VALUES (1, 0, '벨로나 출시는 미정', 1, 'user')")
        assertTrue(visible().none { it.id == g.id })
        assertEquals(0, store.accept(1, listOf(g.id)).count)
        assertEquals("벨로나 출시는 미정", eff()[0].text)
    }

    @Test fun deletingTheRecordingPurgesItsGuesses() = runBlocking {
        store.refreshGlossary(1)
        assertTrue(rows().isNotEmpty())
        TombstoneTables.PURGED.forEach { t -> db.exec("DELETE FROM `$t` WHERE recordingId = ?", listOf(1L)) }
        assertTrue(rows().isEmpty())
        store.refreshGlossary(1)
        db.exec("DELETE FROM recordings WHERE id = 1")
        assertEquals(0L, db.count("SELECT COUNT(*) FROM correction_guesses"))
    }

    @Test fun transcriptWithoutTimesWorksAsOneWholeUtterance() = runBlocking {
        val plain = Transcript("벨로나 출시와 노을빛소리 팀, 빛소리 회의")
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ? WHERE id = 1", listOf(Json.encodeToString(Transcript.serializer(), plain), plain.text))
        store.refreshGlossary(1)
        assertEquals(listOf(listOf(-1, "벨로나", "벨로라", 0), listOf(-1, "빛소리", "노을빛소리", 1)), pending().map(::key))
        val rev0 = rev()
        assertEquals(2, store.accept(1, pending().map { it.id }).count)
        assertEquals("벨로라 출시와 노을빛소리 팀, 노을빛소리 회의", text())
        assertEquals(rev0 + 1, rev())
        assertEquals("glossary", origin(EffectiveTranscript.WHOLE))
        assertTrue(pending().isEmpty())
    }

    @Test fun glossaryChangesRefreshAndEmptyGlossaryClears() = runBlocking {
        store.refreshGlossary(1)
        db.exec("DELETE FROM glossary_terms WHERE term = '노을빛소리'")
        store.refreshGlossary(1)
        assertTrue(pending().none { it.toText == "노을빛소리" })
        db.exec("DELETE FROM glossary_terms")
        store.refreshGlossary(1)
        assertTrue(pending().isEmpty())
    }
}
