package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * M2.1 D: one utterance with several guesses (different pairs and the same pair at several places). Accepting one and
 * rejecting one must leave every guess the user did not touch pending. Made-up text: "벨로라" (product), "노을빛소리" (team).
 */
class GuessMixedDecisionDbTest {
    private lateinit var db: BackupTestDb
    private lateinit var store: GuessStore
    private var now = 1_000L

    private fun w(t: String, s: Long) = TranscriptWord(t, s, s + 400, "A")

    // One utterance: 벨로나 ×4 (nth 0..3), 밸로라 ×2, 빛소리 ×1 → 7 glossary guesses.
    private val words = listOf("벨로나", "밸로라", "벨로나", "빛소리", "벨로나", "밸로라", "벨로나", "회의")
    private val transcript = Transcript(words.joinToString(" "), words.mapIndexed { i, t -> w(t, i * 500L) }, diarized = true)

    @Before fun setUp() {
        db = BackupTestDb()
        store = GuessStore(db, { now++ })
        BackupSamples.recording(db, 1)
        db.exec(
            "UPDATE recordings SET transcriptJson = ?, transcriptText = ? WHERE id = 1",
            listOf(Json.encodeToString(Transcript.serializer(), transcript), transcript.text),
        )
        db.exec("INSERT INTO glossary_terms (term, misheard, pinned, createdAtMs) VALUES (?, ?, 0, 1)", listOf("벨로라", "벨로나\n밸로라"))
        db.exec("INSERT INTO glossary_terms (term, misheard, pinned, createdAtMs) VALUES (?, ?, 0, 1)", listOf("노을빛소리", "빛소리"))
    }

    @After fun tearDown() = db.close()

    private fun rows(status: String) =
        db.query("SELECT * FROM correction_guesses WHERE recordingId = 1 AND status = ? ORDER BY id", listOf(status)).map { GuessStore.row(it) }

    private fun pending() = rows(CorrectionGuessEntity.STATUS_PENDING)
    private fun eff() = EffectiveTranscript.build(transcript, TranscriptEditor.edits(db, 1).values.toList())
    private fun visible() = GuessStore.visible(pending(), eff())
    private fun text() = eff().single().text

    @Test fun acceptOneThenRejectOneKeepsEveryUntouchedGuess() = runBlocking {
        store.refreshGlossary(1)
        assertEquals(7, visible().size)

        val second = pending().single { it.fromText == "벨로나" && it.nth == 1 }
        assertEquals(1, store.accept(1, listOf(second.id)).count)
        assertEquals("벨로나 밸로라 벨로라 빛소리 벨로나 밸로라 벨로나 회의", text())
        assertEquals(6, visible().size)

        val last = visible().last { it.fromText == "벨로나" } // the 4th 벨로나 of the original text
        store.reject(1, listOf(last.id))
        assertEquals("rejecting one guess changes nothing else", 5, visible().size)
        assertEquals(1, rows(CorrectionGuessEntity.STATUS_REJECTED).size)
        assertEquals(1, rows(CorrectionGuessEntity.STATUS_ACCEPTED).size)
        assertEquals(mapOf("벨로나" to 2, "밸로라" to 2, "빛소리" to 1), visible().groupingBy { it.fromText }.eachCount())

        // A glossary refresh (screen open, glossary edit) keeps them too.
        store.refreshGlossary(1)
        assertEquals(5, visible().size)

        // Another accept moves the rest to the new text; the rejected place is not proposed again.
        val names = visible().single { it.fromText == "빛소리" }
        assertEquals(1, store.accept(1, listOf(names.id)).count)
        assertEquals("벨로나 밸로라 벨로라 노을빛소리 벨로나 밸로라 벨로나 회의", text())
        assertEquals(4, visible().size)
        assertEquals(1, rows(CorrectionGuessEntity.STATUS_REJECTED).size)
        // "모두 수락" applies every remaining one; the rejected 벨로나 stays as it was.
        assertEquals(4, store.accept(1, visible().map { it.id }).count)
        assertEquals("벨로라 벨로라 벨로라 노을빛소리 벨로라 벨로라 벨로나 회의", text())
        assertTrue(visible().isEmpty())
    }

    @Test fun eachRemainingGuessStillReplacesItsOwnPlace() = runBlocking {
        store.refreshGlossary(1)
        val third = pending().single { it.fromText == "벨로나" && it.nth == 2 }
        store.accept(1, listOf(third.id)).count
        assertEquals("벨로나 밸로라 벨로나 빛소리 벨로라 밸로라 벨로나 회의", text())
        // The old nth 3 is now nth 2 of 벨로나 in the new text; accepting it changes the last 벨로나.
        val lastOld = visible().filter { it.fromText == "벨로나" }.maxBy { it.nth }
        assertEquals(2, lastOld.nth)
        store.accept(1, listOf(lastOld.id)).count
        assertEquals("벨로나 밸로라 벨로나 빛소리 벨로라 밸로라 벨로라 회의", text())
        assertEquals(5, visible().size)
    }
}
