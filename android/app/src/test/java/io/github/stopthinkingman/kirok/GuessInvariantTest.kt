package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.export.ExportOptions
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * §6 invariant: a PENDING (or REJECTED) guess reaches no transcript, search, summary, Ask, export, share or PC delivery
 * path. Pinned twice: the consumers' outputs on a recording with pending guesses, and a source scan that only the guess
 * store, the database layer and the review screen may name the table.
 */
class GuessInvariantTest {
    private val guessTo = "벨로라추측어"

    @Test fun pendingGuessesReachNoConsumer() = runBlocking {
        val db = BackupTestDb()
        val t = Transcript(
            "벨로나 출시 일정 벨로나 회의",
            listOf(
                TranscriptWord("벨로나", 0, 400, "A"), TranscriptWord("출시", 500, 900, "A"), TranscriptWord("일정", 1000, 1400, "A"),
                TranscriptWord("벨로나", 1500, 1900, "B"), TranscriptWord("회의", 2000, 2400, "B"),
            ),
            diarized = true,
        )
        BackupSamples.recording(db, 1)
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ? WHERE id = 1", listOf(Json.encodeToString(Transcript.serializer(), t), t.text))
        db.exec("INSERT INTO glossary_terms (term, misheard, pinned, createdAtMs) VALUES (?, '벨로나', 0, 1)", listOf(guessTo))
        val store = GuessStore(db)
        store.refreshGlossary(1)
        assertEquals(2L, db.count("SELECT COUNT(*) FROM correction_guesses WHERE status = 'PENDING' AND toText = ?", guessTo))
        // One rejected too: neither state is a correction.
        val one = (db.query("SELECT id FROM correction_guesses ORDER BY id").first()["id"] as Number).toLong()
        store.reject(1, listOf(one))
        SearchIndexer(db).refresh(1)

        val eff = EffectiveTranscript.build(t, TranscriptEditor.edits(db, 1).values.toList())
        // transcript view / FTS source
        assertFalse(EffectiveTranscript.plainText(eff).contains(guessTo))
        assertEquals(t.text, db.query("SELECT transcriptText FROM recordings WHERE id = 1").single()["transcriptText"])
        assertFalse((db.query("SELECT searchExtra FROM recordings WHERE id = 1").single()["searchExtra"] as String?).orEmpty().contains(guessTo))
        // summary / Ask request body (SummarizeWorker.buildRequest formats exactly this)
        for (numbered in listOf(true, false)) assertFalse(EffectiveTranscript.format(eff, emptyMap(), numbered = numbered).contains(guessTo))
        // export / share / PC delivery text
        val input = ExportInput("제목", 0, 1, null, null, EffectiveTranscript.toTranscript(t, eff), utterances = eff)
        assertFalse(ExportFormatter.plainText(input).contains(guessTo))
        assertFalse(ExportFormatter.markdown(input, ExportOptions()).contains(guessTo))
        db.close()
    }

    @Test fun onlyTheGuessLayerNamesTheTable() {
        val root = File("src/main/java/io/github/stopthinkingman/kirok")
        val needles = listOf("correction_guesses", "correctionGuesses", "CorrectionGuessEntity", "CorrectionGuessDao")
        val allowed = setOf(
            "data/db/AppDatabase.kt", "data/db/DaosV6.kt", "data/db/DbMigrationsV6.kt", "data/db/EntitiesV6.kt",
            "data/db/EntitiesV3.kt", // TombstoneTables.PURGED: deleted with the recording
            "data/backup/BackupTables.kt", // classified as never exported
            "data/guess/GuessStore.kt",
            "ui/detail/GuessView.kt", "ui/detail/DetailViewModel.kt", // the review screen
        )
        val users = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> val s = f.readText(); needles.any { it in s } }
            .map { it.relativeTo(root).path }.toSet()
        assertEquals("unexpected readers of correction_guesses", emptySet<String>(), users - allowed)
        // The consumers named in the spec, explicitly.
        for (p in listOf(
            "data/transcript/EffectiveTranscript.kt", "worker/SummarizeWorker.kt", "data/search/SearchIndexer.kt",
            "data/search/SearchQuery.kt", "data/ask/CrossAsk.kt", "data/ask/CrossAskStore.kt", "data/export/ExportFormatter.kt",
            "data/summaries/SummaryDelivery.kt",
        )) {
            val f = File(root, p)
            assertTrue("$p exists", f.isFile)
            assertTrue("$p must not read guesses", needles.none { it in f.readText() })
        }
    }
}
