package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.library.DocBase
import io.github.stopthinkingman.kirok.data.library.EditAnswer
import io.github.stopthinkingman.kirok.data.library.EditsOnScreen
import io.github.stopthinkingman.kirok.data.library.LibraryDoc
import io.github.stopthinkingman.kirok.data.library.LibraryDocs
import io.github.stopthinkingman.kirok.data.library.LibraryJson
import io.github.stopthinkingman.kirok.data.library.LibraryRemote
import io.github.stopthinkingman.kirok.data.library.LibraryScan
import io.github.stopthinkingman.kirok.data.library.LibrarySync
import io.github.stopthinkingman.kirok.data.library.ReadableSet
import io.github.stopthinkingman.kirok.data.library.WebEdit
import io.github.stopthinkingman.kirok.data.library.WebEdits
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.network.bridge.LibraryClient
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LibrarySyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db = BackupTestDb()
    private var now = 1_800_000_000_000L
    private var excluded = emptySet<Long>()
    private val bridge = Bridge()
    private var limit = Long.MAX_VALUE

    @After fun close() { db.close(); assertFalse(EditsOnScreen.any(1, setOf("note"))) }

    private class Bridge : LibraryRemote {
        val docs = linkedMapOf<String, String>()
        val edits = mutableListOf<WebEdit>()
        val answers = mutableListOf<Pair<String, EditAnswer>>()
        val log = mutableListOf<String>()
        /** The phone is gone before the answer arrives. */
        var cut = false
        var onAnswer: () -> Boolean = { true }
        override suspend fun library() = LibraryClient.Remote(docs.mapValues { Hashing.sha256Hex(it.value) }, edits.toList())
        override suspend fun putDoc(uid: String, body: ByteArray, sha: String) { assertEquals(sha, ReadableSet.sha(body)); docs[uid] = body.decodeToString(); log += "put $uid" }
        override suspend fun deleteDoc(uid: String) { docs.remove(uid); edits.removeAll { it.uid == uid }; log += "delete $uid" }
        override suspend fun answer(id: String, a: EditAnswer): Boolean {
            if (cut) throw java.io.IOException("cut")
            if (!onAnswer()) return false
            answers += id to a; edits.removeAll { it.id == id }; log += "answer"
            return true
        }
        fun doc(uid: String) = LibraryJson.decodeFromString(LibraryDoc.serializer(), docs.getValue(uid))
    }

    private fun sha(id: Long) = Hashing.sha256Hex("$id")
    private fun uid(id: Long) = sha(id).take(32)
    private fun rec(id: Long, state: String = "DONE", note: String? = null) {
        BackupSamples.recording(db, id, sha = sha(id), state = state, note = note)
        val r = Json.encodeToString(SummaryResult.serializer(), DocSamples.meeting)
        db.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, resultJson, plainText, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) " +
            "VALUES (?, 'builtin:meeting', '회의', '', 'meeting', 'DONE', 0, ?, '요약', 1, 0, 1, 1, 1)", listOf(id, r))
    }

    private fun purge(id: Long) = db.exec("UPDATE recordings SET state = 'SKIPPED', stateReason = '삭제됨', transcriptText = NULL, transcriptJson = NULL, title = NULL WHERE id = ? AND deletedAtMs IS NOT NULL", listOf(id))
    private val edits get() = WebEdits(db, { purge(it) }) { now }
    private suspend fun round(e: WebEdits = edits, goesOn: suspend () -> Boolean = { true }) =
        LibrarySync(db, bridge, e, { LibraryScan(db, DocSamples.DEVICE, excluded) }, File(tmp.root, "library/web.json"), { it <= limit }).round(goesOn)

    private fun base(id: Long): DocBase = bridge.doc(uid(id)).base
    private fun edit(id: Long, set: WebEdit.Values = WebEdit.Values(), action: String = "", n: Int = 1, rev: Long = 1, base: DocBase = base(id), more: Map<String, String> = emptyMap()) =
        WebEdit("%032x".format(n), uid(id), rev, set, mapOf("title" to base.title, "note" to base.note, "tags" to base.tags, "summary" to base.summary.orEmpty()) + more, action)
            .also { e -> bridge.edits.removeAll { it.id == e.id }; bridge.edits += e }
    private fun text(sql: String, vararg a: Any?) = db.query(sql, a.toList()).single().values.single()?.toString()
    private fun last() = bridge.answers.last().second

    @Test fun sendsWhatChangedAndNothingElse() = runBlocking {
        (1L..3L).forEach { rec(it) }
        excluded = setOf(3)
        assertEquals(2, round().sent)
        assertFalse(uid(3) in bridge.docs)
        assertEquals(LibrarySync.Result(), round())
        db.exec("UPDATE recordings SET userNote = '메모' WHERE id = 1")
        db.exec("UPDATE summaries SET todoStateJson = '[\"x\"]' WHERE recordingId = 2")
        bridge.log.clear()
        // The check is not one of the list, so the second document is made again but not sent.
        assertEquals(1, round().sent)
        // Excluded after it was sent; the phone's cache is lost; the bridge lost a document.
        excluded = setOf(1, 3)
        assertEquals(LibrarySync.Result(deleted = 1), round())
        File(tmp.root, "library/web.json").writeText("{broken")
        assertEquals(LibrarySync.Result(), round())
        bridge.docs.clear()
        assertEquals(1, round().sent)
        assertEquals(setOf(uid(2)), bridge.docs.keys)
    }

    @Test fun appliesEveryFieldAndTheBackupAndTheSearchSeeIt() = runBlocking {
        rec(1)
        round()
        db.exec("DELETE FROM backup_dirty")
        edit(1, WebEdit.Values("  새 제목 ", "새 메모\n", listOf("#가", "나", "가"), "새 요약\n둘째 줄"))
        val e = edits
        assertEquals(1, round(e).sent)
        assertEquals(EditAnswer(EditAnswer.APPLIED, mapOf("title" to "applied", "note" to "applied", "tags" to "applied", "summary" to "applied"), rev = 1), last())
        assertEquals(listOf("put ${uid(1)}", "answer"), bridge.log.takeLast(2))
        val d = bridge.doc(uid(1))
        assertEquals(listOf("새 제목", "새 메모", "가,나", "새 요약\n둘째 줄", "false"), listOf(d.title, d.note, d.tags.joinToString(","), d.primary!!.summary, "${d.titleAuto}"))
        assertEquals("새 요약", text("SELECT firstLine FROM summaries"))
        assertEquals("새 요약", text("SELECT summaryFirstLine FROM recordings"))
        assertTrue(text("SELECT plainText FROM summaries")!!.contains("둘째 줄") && text("SELECT summaryText FROM recordings")!!.contains("둘째 줄"))
        assertEquals("the to-dos stay", listOf("보고서 쓰기", "자료 모으기"), d.primary!!.todos.map { it.text })
        assertEquals("1", text("SELECT COUNT(*) FROM recordings_fts WHERE recordings_fts MATCH '둘째'"))
        assertTrue(text("SELECT searchExtra FROM recordings")!!.contains("나"))
        assertEquals("1", text("SELECT COUNT(*) FROM backup_dirty WHERE recordingId = 1"))
        // Nothing for the automatic saving: the revision it goes by is as before.
        assertEquals("0", text("SELECT inputRev FROM summaries"))
        round()
        assertEquals("forgotten once the bridge has the answer", "0", text("SELECT COUNT(*) FROM library_edits"))
    }

    @Test fun aValueThatChangedOnThePhoneStays() = runBlocking {
        rec(1, note = "처음")
        round()
        edit(1, WebEdit.Values(title = "웹 제목", note = "웹 메모", summary = "웹 요약"))
        db.exec("UPDATE recordings SET userNote = '폰 메모' WHERE id = 1")
        // Another summary is the primary one now.
        db.exec("UPDATE summaries SET templateKey = 'builtin:memo'")
        round()
        assertEquals(mapOf("title" to "applied", "note" to "conflict", "summary" to "conflict"), last().fields)
        assertEquals("conflict", last().outcome)
        assertEquals("폰 메모", text("SELECT userNote FROM recordings"))
        assertEquals("웹 제목", bridge.doc(uid(1)).title)
        // A value that is there already is no conflict, whatever it was made from.
        edit(1, WebEdit.Values(note = "폰 메모"), n = 2, base = DocBase("x", "x", "x", "x"))
        round()
        assertEquals("applied", last().outcome)
        // Without a mark the field cannot be edited.
        edit(1, WebEdit.Values(note = "몰래"), n = 3, base = DocBase())
        round()
        assertEquals("conflict", last().outcome)
    }

    @Test fun theAppEndsBeforeTheAnswerIsSent() = runBlocking {
        rec(1, note = "가")
        round()
        val first = edit(1, WebEdit.Values(note = "나"))
        bridge.cut = true
        assertTrue(runCatching { round() }.isFailure)
        assertEquals("나", text("SELECT userNote FROM recordings"))
        // Changed again on the phone meanwhile: the same edit does not come back over it.
        db.exec("UPDATE recordings SET userNote = '폰' WHERE id = 1")
        bridge.cut = false
        round()
        assertEquals("applied" to "폰", last().outcome to text("SELECT userNote FROM recordings"))
        // The other order: changed again on the web, from the value it once saw.
        val old = base(1)
        edit(1, WebEdit.Values(note = "다"), n = 5, base = old)
        bridge.cut = true
        runCatching { round() }
        bridge.cut = false
        edit(1, WebEdit.Values(note = "라"), n = 5, rev = 2, base = old)
        round()
        assertEquals("applied" to "라", last().outcome to text("SELECT userNote FROM recordings"))
        assertEquals(2L, last().rev)
        // Changed on the web while the answer was on its way.
        edit(1, WebEdit.Values(note = "마"), n = 6)
        bridge.onAnswer = { false }
        assertTrue(round().left)
        assertEquals(first.uid, bridge.edits.single().uid)
    }

    private fun todos(id: Long) = bridge.doc(uid(id)).primary!!.todos
    private fun checked() = text("SELECT todoStateJson FROM summaries WHERE recordingId = 1 AND isPrimary = 1")
    /** As the bridge sends a check: the value the web saw is the mark. */
    private fun tick(todo: String, done: Boolean, saw: Boolean = !done, n: Int = 1, rev: Long = 1) =
        edit(1, WebEdit.Values(todos = mapOf(todo to done)), n = n, rev = rev, more = mapOf("todo:$todo" to if (saw) "1" else "0"))

    @Test fun checksOfTheWebAreTickedOnThePhoneAndSentBack() = runBlocking {
        rec(1)
        round()
        val (report, gather) = todos(1).map { it.id }
        db.exec("DELETE FROM backup_dirty")
        tick(gather, true)
        assertEquals(1, round().sent)
        assertEquals(EditAnswer(EditAnswer.APPLIED, mapOf("todo:$gather" to "applied"), rev = 1), last())
        assertEquals("[\"${LibraryDocs.todoKey("액션 아이템", "자료 모으기")}\"]", checked())
        assertEquals(listOf(false, true), todos(1).map { it.done })
        assertEquals("1", text("SELECT COUNT(*) FROM backup_dirty WHERE recordingId = 1"))
        // Several at once, and off again.
        edit(1, WebEdit.Values(todos = mapOf(gather to false, report to true)), n = 2, more = mapOf("todo:$gather" to "1", "todo:$report" to "0"))
        round()
        assertEquals("applied", last().outcome)
        assertEquals(listOf(true, false), todos(1).map { it.done })
    }

    @Test fun aCheckLandsOnItsOwnSummary() = runBlocking {
        rec(1)
        db.exec("INSERT INTO summaries (recordingId, templateKey, templateName, templateHash, type, state, attempts, resultJson, plainText, todoCount, inputRev, isPrimary, createdAtMs, updatedAtMs) " +
            "SELECT recordingId, 'builtin:memo', templateName, '', type, state, 0, resultJson, plainText, todoCount, 0, 0, 2, 2 FROM summaries")
        round()
        val other = bridge.doc(uid(1)).summaries.single { !it.primary }.todos.first()
        tick(other.id, true)
        round()
        assertEquals("applied", last().outcome)
        assertEquals("the same text in the main summary stays", listOf(false, false), todos(1).map { it.done })
        assertNull(checked())
        assertTrue(bridge.doc(uid(1)).summaries.single { !it.primary }.todos.first().done)
    }

    @Test fun aCheckForAToDoThatWasMadeAgainIsRefused() = runBlocking {
        rec(1)
        round()
        val (report, gather) = todos(1).map { it.id }
        val again = DocSamples.meeting.copy(meeting = DocSamples.meeting.meeting!!.copy(actionItems = listOf("자료 모으기", "회의실 잡기")))
        db.exec("UPDATE summaries SET resultJson = ?", listOf(Json.encodeToString(SummaryResult.serializer(), again)))
        edit(1, WebEdit.Values(todos = mapOf(report to true, gather to true)), more = mapOf("todo:$report" to "0", "todo:$gather" to "0"))
        round()
        assertEquals(EditAnswer(EditAnswer.REJECTED, mapOf("todo:$report" to "rejected", "todo:$gather" to "applied"), WebEdits.REDONE, rev = 1), last())
        // The one that is still there is ticked, and nothing else in its place.
        assertEquals(listOf("자료 모으기" to true, "회의실 잡기" to false), todos(1).map { it.text to it.done })
    }

    @Test fun aCheckThatThePhoneChangedMeanwhile() = runBlocking {
        rec(1)
        round()
        val gather = todos(1).last().id
        val key = LibraryDocs.todoKey("액션 아이템", "자료 모으기")
        // Ticked and unticked on the web (it saw "not done"); the phone ticked it: the phone's stays.
        tick(gather, false, saw = false)
        db.exec("UPDATE summaries SET todoStateJson = ?", listOf("[\"$key\"]"))
        round()
        assertEquals("conflict" to "", last().outcome to last().reason)
        assertEquals("[\"$key\"]", checked())
        // Already as the web wants it: nothing to fight over.
        tick(gather, true, saw = false, n = 2)
        round()
        assertEquals("applied", last().outcome)
        assertEquals("[\"$key\"]", checked())
    }

    @Test fun aCheckChangedOnTheWebWhileTheAnswerWasLost() = runBlocking {
        rec(1)
        round()
        val gather = todos(1).last().id
        tick(gather, true)
        bridge.cut = true
        assertTrue(runCatching { round() }.isFailure)
        // Off again on the phone: the same edit does not tick it a second time.
        db.exec("UPDATE summaries SET todoStateJson = '[]'")
        bridge.cut = false
        round()
        assertEquals("applied" to "[]", last().outcome to checked())
        // Changed again on the web from what it saw first: what this edit set itself is no conflict.
        tick(gather, true, n = 5)
        bridge.cut = true
        runCatching { round() }
        bridge.cut = false
        tick(gather, false, saw = false, n = 5, rev = 2)
        round()
        assertEquals("applied" to "[]", last().outcome to checked())
        assertEquals(2L, last().rev)
    }

    @Test fun whatIsBeingTypedWaits() = runBlocking {
        rec(1, note = "가")
        round()
        edit(1, WebEdit.Values(note = "웹"))
        EditsOnScreen.begin(1, "note")
        val n = bridge.answers.size
        round()
        assertEquals(n to "가", bridge.answers.size to text("SELECT userNote FROM recordings"))
        db.exec("UPDATE recordings SET userNote = '가나' WHERE id = 1")
        EditsOnScreen.end(1, "note")
        round()
        assertEquals("conflict" to "가나", last().outcome to text("SELECT userNote FROM recordings"))
    }

    @Test fun deletedOnTheWebAndBroughtBack() = runBlocking {
        rec(1, note = "남음")
        db.exec("INSERT INTO cost_ledger (recordingId, monthKey, audioMs, costMicros, createdAtMs) VALUES (1, '2026-12', 1, 1, 1)")
        round()
        edit(1, action = WebEdit.TRASH)
        round()
        assertEquals("applied", last().outcome)
        assertTrue(bridge.doc(uid(1)).trashed)
        assertEquals("남음" to "0", text("SELECT userNote FROM recordings") to text("SELECT COUNT(*) FROM cost_ledger"))
        // The same trash as the phone's: the row, with the day it went in.
        assertEquals(now.toString(), text("SELECT deletedAtMs FROM recordings"))
        edit(1, WebEdit.Values(note = "휴지통에서"), action = WebEdit.RESTORE, n = 2)
        val e = edits
        round(e)
        assertEquals(setOf(1L), e.restored)
        assertNull(text("SELECT deletedAtMs FROM recordings"))
        assertFalse(bridge.doc(uid(1)).trashed)
        assertEquals("휴지통에서", text("SELECT userNote FROM recordings"))
    }

    @Test fun deletedOnThePhoneIsInTheWebTrashAndCanBeRestoredThere() = runBlocking {
        rec(1, note = "남음")
        round()
        db.exec("UPDATE recordings SET deletedAtMs = ? WHERE id = 1", listOf(now))
        round()
        assertTrue(bridge.doc(uid(1)).trashed)
        edit(1, action = WebEdit.RESTORE)
        val e = edits
        round(e)
        assertEquals("applied" to setOf(1L), last().outcome to e.restored)
        assertNull(text("SELECT deletedAtMs FROM recordings"))
        assertFalse(bridge.doc(uid(1)).trashed)
        // Deleted again and then "for good" on the web.
        db.exec("UPDATE recordings SET deletedAtMs = ? WHERE id = 1", listOf(now))
        round()
        edit(1, action = WebEdit.PURGE, n = 2)
        assertEquals(1, round().deleted)
        assertEquals("applied", last().outcome)
        assertEquals("삭제됨", text("SELECT stateReason FROM recordings"))
        edit(1, WebEdit.Values(note = "늦음"), n = 3, base = DocBase("a", "a", "a"))
        round()
        assertEquals("rejected" to WebEdits.GONE, last().outcome to last().reason)
    }

    @Test fun wipedAtOnce() = runBlocking {
        (1L..4L).forEach { rec(it) }
        round()
        // Trash and "delete for good" before the phone came by: one edit.
        edit(1, action = WebEdit.PURGE, n = 1)
        edit(2, action = WebEdit.TRASH, n = 2)
        round()
        assertEquals("삭제됨", text("SELECT stateReason FROM recordings WHERE id = 1"))
        assertFalse(uid(1) in bridge.docs)
        // Brought back on the phone; the web still has it in the trash.
        db.exec("UPDATE recordings SET deletedAtMs = NULL WHERE id = 2")
        edit(2, action = WebEdit.PURGE, n = 3)
        round()
        assertEquals("rejected" to WebEdits.BACK, last().outcome to last().reason)
        assertNotEquals(null, text("SELECT transcriptText FROM recordings WHERE id = 2"))
        // Not known what the web had seen: nothing is lost.
        edit(3, action = WebEdit.PURGE, n = 4)
        File(tmp.root, "library/web.json").delete()
        round()
        assertEquals("applied" to "3", last().outcome to text("SELECT group_concat(id) FROM recordings WHERE deletedAtMs IS NOT NULL AND id = 3"))
        assertNotEquals(null, text("SELECT transcriptText FROM recordings WHERE id = 3"))
        // Wiped, and ended before that was noted.
        db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 4")
        purge(4)
        edit(4, action = WebEdit.PURGE, n = 5)
        round()
        assertEquals("applied", bridge.answers.last { it.first.endsWith("5") }.second.outcome)
    }

    @Test fun whatIsBeingTranscribedOrSummarizedIsNotDeletedYet() = runBlocking {
        (1L..2L).forEach { rec(it) }
        round()
        db.exec("UPDATE recordings SET state = 'SUMMARIZING' WHERE id = 1")
        db.exec("UPDATE summaries SET state = 'RUNNING' WHERE recordingId = 2")
        edit(1, action = WebEdit.TRASH, n = 1); edit(2, action = WebEdit.PURGE, n = 2)
        round()
        assertEquals(0 to 2, bridge.answers.size to bridge.edits.size)
        assertEquals("0", text("SELECT COUNT(*) FROM recordings WHERE deletedAtMs IS NOT NULL"))
        db.exec("UPDATE recordings SET state = 'DONE' WHERE id = 1")
        round()
        assertEquals(1, bridge.answers.size)
        // Being transcribed again: what the web has stays there.
        db.exec("UPDATE recordings SET state = 'TRANSCRIBING', transcriptText = NULL, transcriptJson = NULL WHERE id = 2")
        db.exec("DELETE FROM summaries WHERE recordingId = 2")
        assertEquals(0, round().deleted)
    }

    @Test fun aLongFirstRoundGoesOnAndMobileDataHasALimit() = runBlocking {
        (1L..5L).forEach { rec(it) }
        limit = 10
        assertTrue(round().held)
        limit = Long.MAX_VALUE
        var n = 0
        assertTrue(round { ++n < 3 }.left)
        assertEquals(2, bridge.docs.size)
        assertEquals(3, round().sent)
        edit(1, WebEdit.Values(note = "나"))
        db.exec("UPDATE recordings SET userNote = '큼'  WHERE id = 2")
        limit = 10
        assertTrue(round().held)
        assertEquals("the answer to an edit does not wait", "applied" to "나", last().outcome to bridge.doc(uid(1)).note)
    }

    @Test fun thePhoneOpensTheAddressItKnows() {
        fun url(u: String) = LibraryClient.LoginCode("AB12", u).phoneUrl("https://pc.example.ts.net/")
        assertEquals("https://pc.example.ts.net/web/#code=AB12", url("http://127.0.0.1:8787/web/#code=AB12"))
        assertEquals("https://other.example/web/#code=AB12", url("https://other.example/web/#code=AB12"))
    }
}
