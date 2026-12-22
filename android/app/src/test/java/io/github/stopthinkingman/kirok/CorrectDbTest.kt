package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.correct.CorrectRules
import io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity
import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.export.ExportFormatter
import io.github.stopthinkingman.kirok.data.export.ExportInput
import io.github.stopthinkingman.kirok.data.guess.GuessRules
import io.github.stopthinkingman.kirok.data.guess.GuessStore
import io.github.stopthinkingman.kirok.data.guess.TermSuggestStore
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * M3 AI guesses against real SQLite: `GuessStore.putAi`, accept with remaining AI guesses moving to the new text, the
 * accepted pair → 단어 등록 추천, and the invariant that a PENDING AI guess reaches no consumer. Made-up text only.
 */
class CorrectDbTest {
    private lateinit var db: BackupTestDb
    private lateinit var store: GuessStore
    private var now = 1_000L

    private fun w(t: String, s: Long, sp: String) = TranscriptWord(t, s, s + 400, sp)

    /** u0 (ws 0, A): "벨로나 회이는 삼 층 노을빛 팀" / u1 (ws 6, B): "네 그럼 벨로나 자료는 제가 할게요". */
    private val transcript = Transcript(
        "벨로나 회이는 삼 층 노을빛 팀 네 그럼 벨로나 자료는 제가 할게요",
        listOf(
            w("벨로나", 0, "A"), w("회이는", 500, "A"), w("삼", 1000, "A"), w("층", 1500, "A"), w("노을빛", 2000, "A"), w("팀", 2500, "A"),
            w("네", 3000, "B"), w("그럼", 3500, "B"), w("벨로나", 4000, "B"), w("자료는", 4500, "B"), w("제가", 5000, "B"), w("할게요", 5500, "B"),
        ),
        diarized = true,
    )
    private val u0 = "벨로나 회이는 삼 층 노을빛 팀"
    private val u1 = "네 그럼 벨로나 자료는 제가 할게요"

    @Before fun setUp() {
        db = BackupTestDb()
        store = GuessStore(db, { now++ })
        BackupSamples.recording(db, 1)
        db.exec("UPDATE recordings SET transcriptJson = ?, transcriptText = ? WHERE id = 1", listOf(Json.encodeToString(Transcript.serializer(), transcript), transcript.text))
    }

    @After fun tearDown() = db.close()

    private fun c(u: Int, from: String, to: String, kind: String = "name") = CorrectionWire(u, from, to, kind, "high", "이유 $from")
    private fun rows(status: String? = null, source: String? = null) =
        db.query("SELECT * FROM correction_guesses WHERE recordingId = 1 ORDER BY wordStart, id").map { GuessStore.row(it) }
            .filter { (status == null || it.status == status) && (source == null || it.source == source) }
    private fun eff() = EffectiveTranscript.build(transcript, TranscriptEditor.edits(db, 1).values.toList())
    private fun visible() = GuessStore.visible(rows(CorrectionGuessEntity.STATUS_PENDING), eff())
    private fun text(ws: Int) = eff().single { it.wordStart == ws }.text
    private fun h(s: String) = GuessRules.hash(s)
    private fun three() = mapOf(0 to listOf(c(0, "벨로나", "벨로라"), c(0, "회이는", "회의는", "homophone"), c(0, "노을빛", "노을빛소리")))

    @Test fun putAiStoresPendingAiRowsWithDetails() = runBlocking {
        assertEquals(3, store.putAi(1, mapOf(0 to h(u0)), three()))
        val r = rows(source = GuessRules.SOURCE_AI)
        assertEquals(listOf("벨로나", "회이는", "노을빛"), r.map { it.fromText })
        assertTrue(r.all { it.status == CorrectionGuessEntity.STATUS_PENDING && it.sourceHash == h(u0) && it.confidence == "high" && it.nth == 0 })
        assertEquals(listOf("name", "homophone", "name"), r.map { it.kind })
        assertEquals("이유 회이는", r[1].reason)
        assertEquals(3, visible().size)
        assertEquals("the transcript itself is untouched", transcript.text, db.query("SELECT transcriptText FROM recordings WHERE id = 1").single()["transcriptText"])
    }

    @Test fun deletedRecordingStoresNothing() = runBlocking {
        db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 1")
        assertEquals(0, store.putAi(1, mapOf(0 to h(u0)), three()))
        assertEquals(0, store.putAi(2, mapOf(0 to h(u0)), three()))
        assertTrue(rows().isEmpty())
    }

    @Test fun resultForAnUtteranceEditedMeanwhileIsDropped() = runBlocking {
        store.editor.setText(1, 6, "네 그럼 벨로나 자료는 내일 할게요")
        val n = store.putAi(1, mapOf(0 to h(u0), 6 to h(u1)), three() + (6 to listOf(c(1, "벨로나", "벨로라"))))
        assertEquals(3, n)
        assertTrue(rows().none { it.wordStart == 6 })
    }

    @Test fun rerunReplacesOnlyPendingAiAndKeepsDecisions() = runBlocking {
        store.putAi(1, mapOf(0 to h(u0)), three())
        val rej = rows().single { it.fromText == "노을빛" }
        store.reject(1, listOf(rej.id))
        val before = rows(CorrectionGuessEntity.STATUS_PENDING).map { it.id }
        // Second run: the same three again. The rejected pair is not stored again; PENDING ai rows are replaced.
        assertEquals(2, store.putAi(1, mapOf(0 to h(u0)), three()))
        assertEquals(1, rows(CorrectionGuessEntity.STATUS_REJECTED).size)
        val after = rows(CorrectionGuessEntity.STATUS_PENDING)
        assertEquals(listOf("벨로나", "회이는"), after.map { it.fromText })
        assertTrue("replaced, not kept", after.none { it.id in before })
    }

    @Test fun glossaryGuessAlreadyThereIsNotDuplicated() = runBlocking {
        db.exec("INSERT INTO glossary_terms (term, misheard, pinned, createdAtMs) VALUES ('벨로라', '벨로나', 0, 1)")
        store.refreshGlossary(1)
        assertEquals(2, rows(source = GuessRules.SOURCE_GLOSSARY).size)
        assertEquals(2, store.putAi(1, mapOf(0 to h(u0)), three()))
        assertTrue(rows(source = GuessRules.SOURCE_AI).none { it.fromText == "벨로나" })
        assertEquals(4, visible().size)
    }

    @Test fun acceptOneAiGuessMovesTheOthers() = runBlocking {
        store.putAi(1, mapOf(0 to h(u0)), three())
        val mid = rows().single { it.fromText == "회이는" }
        val r = store.accept(1, listOf(mid.id))
        assertEquals(1, r.count)
        assertEquals(listOf(CorrectRules.Applied("회이는", "회의는", "homophone", "ai")), r.applied)
        assertEquals("벨로나 회의는 삼 층 노을빛 팀", text(0))
        assertEquals("ai", db.query("SELECT origin FROM transcript_edits WHERE recordingId = 1 AND wordStart = 0").single()["origin"])
        val rest = visible()
        assertEquals(listOf("벨로나", "노을빛"), rest.map { it.fromText })
        assertTrue(rest.all { it.sourceHash == h(text(0)) })
        // Each one still replaces its own place.
        store.accept(1, listOf(rest.last().id))
        assertEquals("벨로나 회의는 삼 층 노을빛소리 팀", text(0))
        store.accept(1, visible().map { it.id })
        assertEquals("벨로라 회의는 삼 층 노을빛소리 팀", text(0))
        assertTrue(visible().isEmpty())
    }

    @Test fun anOverlappingGuessGoesAndAcceptAllIsOneRevision() = runBlocking {
        store.putAi(1, mapOf(0 to h(u0)), mapOf(0 to listOf(c(0, "벨로나 회이는", "벨로라 회의는", "other"), c(0, "회이는", "회의는", "homophone"), c(0, "노을빛", "노을빛소리"))))
        val wide = rows().single { it.fromText == "벨로나 회이는" }
        store.accept(1, listOf(wide.id))
        assertEquals("the overlapping guess is gone", listOf("노을빛"), visible().map { it.fromText })
        // "모두 수락" with several guesses at once: one transcriptRev step.
        db.exec("DELETE FROM correction_guesses")
        db.exec("DELETE FROM transcript_edits")
        db.exec("UPDATE recordings SET transcriptRev = 0 WHERE id = 1")
        store.putAi(1, mapOf(0 to h(u0), 6 to h(u1)), three() + (6 to listOf(c(1, "벨로나", "벨로라"))))
        val r = store.accept(1, visible().map { it.id })
        assertEquals(4, r.count)
        assertEquals(1L, db.count("SELECT transcriptRev FROM recordings WHERE id = 1"))
        assertEquals("벨로라 회의는 삼 층 노을빛소리 팀", text(0))
        assertEquals("네 그럼 벨로라 자료는 제가 할게요", text(6))
    }

    @Test fun acceptedAiPairIsRecordedOnceAndNameShowsAtOnce() = runBlocking {
        val terms = TermSuggestStore(db, { e: GlossaryTermEntity -> db.insert("glossary_terms", mapOf("term" to e.term, "misheard" to e.misheard, "pinned" to 0L, "createdAtMs" to 1L)) }, { now++ })
        store.putAi(1, mapOf(0 to h(u0)), three())
        val r = store.accept(1, rows(CorrectionGuessEntity.STATUS_PENDING).filter { it.fromText != "노을빛" }.map { it.id })
        assertEquals(2, r.count)
        // What DetailViewModel.acceptGuesses does with the result.
        var shown = 0
        for ((source, pairs) in CorrectRules.termNotes(r.applied).groupBy({ it.second }, { it.first })) shown += terms.note(pairs, source).size
        assertEquals("the name pair shows at once; the homophone waits for a second sighting", 1, shown)
        val sug = db.query("SELECT misheard, term, source, count FROM term_suggestions ORDER BY misheard")
        assertEquals(listOf("벨로나|벨로라|ai|1", "회이는|회의는|edit|1"), sug.map { "${it["misheard"]}|${it["term"]}|${it["source"]}|${it["count"]}" })
        // The accept's own text change went through the editor, not a manual edit: no third record.
        assertEquals(2L, db.count("SELECT COUNT(*) FROM term_suggestions"))
    }

    @Test fun pendingAiGuessReachesNoConsumer() = runBlocking {
        val secret = "벨로라에이아이추측"
        store.putAi(1, mapOf(0 to h(u0), 6 to h(u1)), mapOf(0 to listOf(c(0, "벨로나", secret)), 6 to listOf(c(1, "벨로나", secret))))
        val one = rows().first()
        store.reject(1, listOf(one.id))
        SearchIndexer(db).refresh(1)
        val e = eff()
        assertFalse(EffectiveTranscript.plainText(e).contains(secret))
        for (numbered in listOf(true, false)) assertFalse(EffectiveTranscript.format(e, emptyMap(), numbered = numbered).contains(secret))
        assertFalse((db.query("SELECT searchExtra FROM recordings WHERE id = 1").single()["searchExtra"] as String?).orEmpty().contains(secret))
        val input = ExportInput("제목", 0, 1, null, null, EffectiveTranscript.toTranscript(transcript, e), utterances = e)
        assertFalse(ExportFormatter.plainText(input).contains(secret))
    }
}
