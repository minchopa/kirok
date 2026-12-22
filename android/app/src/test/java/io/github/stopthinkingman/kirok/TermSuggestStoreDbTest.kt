package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.db.TermSuggestionEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryFull
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.data.guess.TermSuggestRules.Pair2
import io.github.stopthinkingman.kirok.data.guess.TermSuggestStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 단어 등록 추천 store against real SQLite. Glossary writes mirror `GlossaryStore.save` (same table, same cap). */
class TermSuggestStoreDbTest {
    private lateinit var db: BackupTestDb
    private lateinit var store: TermSuggestStore
    private var now = 1_000L
    private var maxTerms = GlossaryRules.MAX_TERMS

    /** Same contract as GlossaryStore.save: update by id or term, insert under the cap, else GlossaryFull. */
    private fun save(e: GlossaryTermEntity): Long {
        val id = if (e.id != 0L) e.id else db.query("SELECT id FROM glossary_terms WHERE term = ?", listOf(e.term)).firstOrNull()?.get("id")?.let { (it as Number).toLong() } ?: 0L
        if (id != 0L) {
            db.exec("UPDATE glossary_terms SET term = ?, misheard = ?, note = ?, pinned = ? WHERE id = ?", listOf(e.term, e.misheard, e.note, if (e.pinned) 1 else 0, id))
            return id
        }
        if (db.count("SELECT COUNT(*) FROM glossary_terms") >= maxTerms) throw GlossaryFull()
        return db.insert("glossary_terms", mapOf("term" to e.term, "misheard" to e.misheard, "note" to e.note, "pinned" to 0L, "createdAtMs" to 1L))
    }

    @Before fun setUp() {
        db = BackupTestDb()
        store = TermSuggestStore(db, { save(it) }, { now++ })
    }

    @After fun tearDown() = db.close()

    private fun row(term: String, misheard: String): TermSuggestionEntity? =
        db.query("SELECT * FROM term_suggestions WHERE term = ? AND misheard = ?", listOf(term, misheard)).firstOrNull()?.let {
            TermSuggestionEntity((it["id"] as Number).toLong(), it["term"] as String, it["misheard"] as String, it["source"] as String,
                (it["count"] as Number).toInt(), it["status"] as String, (it["createdAtMs"] as Number).toLong(), (it["updatedAtMs"] as Number).toLong())
        }

    private fun misheardOf(term: String) =
        db.query("SELECT misheard FROM glossary_terms WHERE term = ?", listOf(term)).singleOrNull()?.get("misheard") as String?

    @Test fun samePairTwiceCountsTwoAndShowsOnTheSecondEdit() = runBlocking {
        val p = Pair2("벨로나", "벨로라")
        assertTrue("an edit pair is not shown on its first sighting", store.note(listOf(p), "edit").isEmpty())
        val shown = store.note(listOf(p), "edit")
        assertEquals(listOf("벨로나" to "벨로라"), shown.map { it.misheard to it.term })
        assertEquals(2, row("벨로라", "벨로나")!!.count)
        assertTrue("already shown: not announced again", store.note(listOf(p), "edit").isEmpty())
        assertEquals(1, TermSuggestStore.shown(listOf(row("벨로라", "벨로나")!!)).size)
        // find & replace pairs are shown at once; unacceptable ones are not recorded at all
        assertEquals(1, store.note(listOf(Pair2("밸로라", "벨로라")), "replace").size)
        assertTrue(store.note(listOf(Pair2("벨로라가", "벨로라는")), "replace").isEmpty())
        assertNull(row("벨로라는", "벨로라가"))
        // a later sighting from another source changes only the count and the time
        store.note(listOf(p), "replace")
        assertEquals("edit", row("벨로라", "벨로나")!!.source)
        assertEquals(4, row("벨로라", "벨로나")!!.count)
    }

    @Test fun rejectedPairNeverComesBack() = runBlocking {
        val p = Pair2("벨로나", "벨로라")
        store.note(listOf(p), "replace")
        store.reject(row("벨로라", "벨로나")!!.id)
        assertTrue(store.note(listOf(p), "replace").isEmpty())
        assertEquals(TermSuggestionEntity.STATUS_REJECTED, row("벨로라", "벨로나")!!.status)
        assertEquals(2, row("벨로라", "벨로나")!!.count)
    }

    @Test fun pairAlreadyInTheGlossaryIsNotRecorded() = runBlocking {
        save(GlossaryTermEntity(term = "벨로라", misheard = "벨로나"))
        assertTrue(store.note(listOf(Pair2("벨로나", "벨로라")), "replace").isEmpty())
        assertNull(row("벨로라", "벨로나"))
    }

    @Test fun addPutsTermAndMisheardIntoTheGlossary() = runBlocking {
        store.note(listOf(Pair2("벨로나", "벨로라")), "replace")
        assertEquals(TermSuggestStore.AddResult.Added, store.add(row("벨로라", "벨로나")!!.id))
        assertEquals("벨로나", misheardOf("벨로라"))
        assertEquals(TermSuggestionEntity.STATUS_ADDED, row("벨로라", "벨로나")!!.status)
        // a second mis-hearing of the same term is appended
        store.note(listOf(Pair2("밸로라", "벨로라")), "replace")
        store.add(row("벨로라", "밸로라")!!.id)
        assertEquals("벨로나\n밸로라", misheardOf("벨로라"))
        assertEquals(1L, db.count("SELECT COUNT(*) FROM glossary_terms"))
        assertTrue(TermSuggestStore.shown(listOfNotNull(row("벨로라", "벨로나"), row("벨로라", "밸로라"))).isEmpty())
    }

    @Test fun moreThanFiveMisheardIsRefused() = runBlocking {
        save(GlossaryTermEntity(term = "벨로라", misheard = "가나다\n라마바\n사아자\n차카타\n파하가"))
        store.note(listOf(Pair2("벨로나", "벨로라")), "replace")
        val id = row("벨로라", "벨로나")!!.id
        assertEquals(TermSuggestStore.AddResult.TooManyMisheard, store.add(id))
        assertEquals(TermSuggestionEntity.STATUS_PENDING, row("벨로라", "벨로나")!!.status)
        assertEquals("가나다\n라마바\n사아자\n차카타\n파하가", misheardOf("벨로라"))
        assertEquals("잘못 들린 표기는 5개까지입니다", TermSuggestStore.TOO_MANY_MISHEARD)
    }

    @Test fun fullGlossaryKeepsTheSuggestion() = runBlocking {
        maxTerms = 1
        save(GlossaryTermEntity(term = "노을빛소리"))
        store.note(listOf(Pair2("벨로나", "벨로라")), "replace")
        val r = store.add(row("벨로라", "벨로나")!!.id)
        assertTrue(r is TermSuggestStore.AddResult.Full)
        assertEquals(GlossaryFull().message, (r as TermSuggestStore.AddResult.Full).message)
        assertEquals(TermSuggestionEntity.STATUS_PENDING, row("벨로라", "벨로나")!!.status)
    }

    @Test fun atMostFiftyPendingOldestGoFirst() = runBlocking {
        for (i in 0 until 55) store.note(listOf(Pair2("가나다$i", "라마바$i")), "replace")
        assertEquals(50L, db.count("SELECT COUNT(*) FROM term_suggestions WHERE status = 'PENDING'"))
        for (i in 0 until 5) assertNull(row("라마바$i", "가나다$i"))
        for (i in 5 until 55) assertTrue(row("라마바$i", "가나다$i") != null)
        // decided rows do not count against the cap and are never trimmed
        store.reject(row("라마바5", "가나다5")!!.id)
        store.note(listOf(Pair2("가나다x", "라마바x")), "replace")
        assertEquals(50L, db.count("SELECT COUNT(*) FROM term_suggestions WHERE status = 'PENDING'"))
        assertEquals(TermSuggestionEntity.STATUS_REJECTED, row("라마바5", "가나다5")!!.status)
    }
}
