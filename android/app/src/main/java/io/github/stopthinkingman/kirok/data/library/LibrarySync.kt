package io.github.stopthinkingman.kirok.data.library

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.Tags
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.data.repo.RecordingDeleter
import io.github.stopthinkingman.kirok.data.search.SearchIndexer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/** The bridge, as one round uses it. */
interface LibraryRemote {
    suspend fun library(): io.github.stopthinkingman.kirok.network.bridge.LibraryClient.Remote
    suspend fun putDoc(uid: String, body: ByteArray, sha: String)
    suspend fun deleteDoc(uid: String)
    /** False: changed again on the web meanwhile. */
    suspend fun answer(id: String, a: EditAnswer): Boolean
}

/** What of a recording is being typed on the screen now. An edit of the web waits until that is saved. */
object EditsOnScreen {
    private val open = HashMap<Pair<Long, String>, Int>()
    @Synchronized fun begin(id: Long, field: String) { open.merge(id to field, 1, Int::plus) }
    @Synchronized fun end(id: Long, field: String) { open.computeIfPresent(id to field) { _, n -> (n - 1).takeIf { it > 0 } } }
    @Synchronized fun any(id: Long, fields: Set<String>) = fields.any { (id to it) in open }
}

/**
 * Applies what was changed on the web (WEB_LIBRARY_PLAN §3, §4). Each edit is one transaction: the values are compared with
 * the marks the edit was made from, changed, and the answer is noted. An edit that comes again gets the same answer.
 */
class WebEdits(
    private val sql: BackupSql,
    /** Wipes hidden recordings the way the app does. */
    private val purge: suspend (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val marksSer = MapSerializer(String.serializer(), String.serializer())

    /** Ids of recordings that came back. */
    val restored = mutableSetOf<Long>()
    /** Ids of recordings the web deleted. */
    val hidden = mutableSetOf<Long>()
    var changed = 0
        private set

    /**
     * Null: not now, no answer. [sentTrashed]: whether the document the bridge has says the recording is in the trash; null:
     * certain, or the recording was changed here since. See [LibrarySync.seenTrashed].
     */
    suspend fun apply(e: WebEdit, id: Long?, sentTrashed: Boolean?): EditAnswer? {
        noted(e.id)?.let { (rev, answer) -> if (rev == e.rev) return answer }
        val row = id?.let(::row)
        if (row == null || purged(row)) {
            if (row != null && e.action == WebEdit.PURGE) return EditAnswer(EditAnswer.APPLIED, rev = e.rev)
            return EditAnswer(EditAnswer.REJECTED, reason = GONE, rev = e.rev)
        }
        if (EditsOnScreen.any(id, e.values.fields)) return null
        val removing = e.action == WebEdit.TRASH || e.action == WebEdit.PURGE
        if (removing && busy(id, row)) return null
        val hidden = row["deletedAtMs"] != null
        val hid = noted(e.id)?.third?.get(HIDDEN)
        if (removing && !hidden && (sentTrashed == true || hid != null)) {
            // Brought back on the phone after the web saw it in the trash, or after this same edit put it there.
            return tx(e, id) { EditAnswer(EditAnswer.REJECTED, reason = BACK, rev = e.rev) }
        }
        val hideAt = clock().takeIf { removing && !hidden }
        // Not known what the web saw: into the trash only, nothing is lost. Asked again from there, it is another edit.
        val wipe = e.action == WebEdit.PURGE && (if (hidden) hid != UNSURE else sentTrashed == false)
        if (wipe) {
            hideAt?.let { at -> sql.tx { hide(id, at) } }
            purge(id)
            if (row(id)?.let(::purged) != true) return null
            this.hidden += id
            changed++
            return tx(e, id) { EditAnswer(EditAnswer.APPLIED, rev = e.rev) }
        }
        return tx(e, id) { marks ->
            val fields = e.values.fields.associateWith { f -> set(e, id, f, marks) }
            if (!removing) marks -= HIDDEN else if (hideAt != null) marks[HIDDEN] = if (sentTrashed == null) UNSURE else SURE
            when {
                hideAt != null -> hide(id, hideAt)
                e.action == WebEdit.RESTORE && hidden -> {
                    sql.exec("UPDATE recordings SET deletedAtMs = NULL, updatedAtMs = ? WHERE id = ?", listOf(clock(), id))
                    restored += id
                    changed++
                }
            }
            val outcome = when {
                e.action.isNotEmpty() || fields.values.all { it == EditAnswer.APPLIED } -> EditAnswer.APPLIED
                else -> fields.values.first { it != EditAnswer.APPLIED }
            }
            val gone = fields.any { (f, o) -> f.startsWith(WebEdit.TODO) && o == EditAnswer.REJECTED }
            EditAnswer(outcome, fields, reason = if (gone) REDONE else "", rev = e.rev)
        }
    }

    private suspend fun tx(e: WebEdit, id: Long, block: (MutableMap<String, String>) -> EditAnswer): EditAnswer = sql.tx {
        val marks = noted(e.id)?.third.orEmpty().toMutableMap()
        val a = block(marks)
        if (WebEdit.TAGS in e.values.fields) runBlocking { SearchIndexer(sql).refresh(id) }
        sql.exec("DELETE FROM library_edits WHERE id = ?", listOf(e.id))
        sql.exec("INSERT INTO library_edits (id, rev, answer, marks) VALUES (?, ?, ?, ?)",
            listOf(e.id, e.rev, json.encodeToString(EditAnswer.serializer(), a), json.encodeToString(marksSer, marks)))
        a
    }

    private fun hide(id: Long, at: Long) {
        // As RecordingDeleter.softDelete: an open reservation would stay on the total of the month.
        sql.exec("DELETE FROM cost_ledger WHERE recordingId = ? AND interactionId IS NULL", listOf(id))
        sql.exec("UPDATE recordings SET deletedAtMs = ?, updatedAtMs = ? WHERE id = ? AND deletedAtMs IS NULL", listOf(at, at, id))
        changed++
        hidden += id
    }

    /** [marks]: what this same edit has set before, when it was changed again on the web. */
    private fun set(e: WebEdit, id: Long, field: String, marks: MutableMap<String, String>): String {
        val v = e.values
        val r = row(id) ?: return EditAnswer.CONFLICT
        val now: String
        val new: String
        val write: () -> Unit
        when (field) {
            WebEdit.TITLE -> {
                val t = v.title!!.trim().ifEmpty { null }
                now = DocMarks.title(r["title"] as? String); new = DocMarks.title(t)
                write = { update(id, "title = ?, titleEdited = ?", t, if (t == null) 0 else 1) }
            }
            WebEdit.NOTE -> {
                val n = v.note!!.trimEnd().ifBlank { null }
                now = DocMarks.note(r["userNote"] as? String); new = DocMarks.note(n)
                write = { update(id, "userNote = ?", n) }
            }
            WebEdit.TAGS -> {
                val t = Tags.encode(v.tags!!)
                now = DocMarks.tags(Tags.parse(r["tags"] as? String)); new = DocMarks.tags(Tags.parse(t))
                write = { update(id, "tags = ?", t) }
            }
            WebEdit.SUMMARY -> {
                val (s, result) = LibraryDocs.summaries(sql, id).firstOrNull { it.isPrimary }?.let { s -> LibraryDocs.result(s)?.let { s to it } } ?: return EditAnswer.CONFLICT
                now = DocMarks.summary(s.templateKey, result.summary); new = DocMarks.summary(s.templateKey, v.summary!!)
                write = { summary(id, s.id, result.copy(summary = v.summary)) }
            }
            else -> {
                val todo = field.removePrefix(WebEdit.TODO)
                // No summary has it any more: it was made again since the web showed it.
                val (s, key) = LibraryDocs.summaries(sql, id).firstNotNullOfOrNull { s -> LibraryDocs.todoKeys(s)[todo]?.let { s to it } } ?: return EditAnswer.REJECTED
                val checks = LibraryDocs.checks(s)
                val done = v.todos!!.getValue(todo)
                now = DocMarks.done(key in checks); new = DocMarks.done(done)
                write = {
                    sql.exec("UPDATE summaries SET todoStateJson = ? WHERE id = ?", listOf(LibraryDocs.checksJson(if (done) checks + key else checks - key), s.id))
                }
            }
        }
        if (now != new) {
            // An empty mark would mean the field was not to be edited.
            val base = e.base[field].orEmpty()
            if (now != base && now != marks[field]) return EditAnswer.CONFLICT
            write()
            changed++
        }
        marks[field] = new
        return EditAnswer.APPLIED
    }

    private fun update(id: Long, set: String, vararg values: Any?) =
        sql.exec("UPDATE recordings SET $set, updatedAtMs = ? WHERE id = ?", values.toList() + clock() + id)

    /** As SummaryStore: the primary summary is also in the columns of the recording. The triggers keep the search index. */
    private fun summary(id: Long, summaryId: Long, r: SummaryResult) {
        val text = json.encodeToString(SummaryResult.serializer(), r)
        sql.exec("UPDATE summaries SET resultJson = ?, plainText = ?, firstLine = ?, updatedAtMs = ? WHERE id = ?", listOf(text, r.toPlainText(), r.firstLine, clock(), summaryId))
        update(id, "summaryJson = ?, summaryText = ?, summaryFirstLine = ?", text, r.toPlainText(), r.firstLine)
    }

    private fun row(id: Long) = sql.query("SELECT title, userNote, tags, state, stateReason, deletedAtMs FROM recordings WHERE id = ?", listOf(id)).firstOrNull()
    private fun purged(r: SqlRow) = r["deletedAtMs"] != null && r["state"] == "SKIPPED" && r["stateReason"] == RecordingDeleter.PURGED_REASON
    private fun busy(id: Long, r: SqlRow) = RecordingDeleter.IN_PROGRESS.any { it.name == r["state"] } ||
        sql.query("SELECT 1 FROM summaries WHERE recordingId = ? AND state = 'RUNNING'", listOf(id)).isNotEmpty()

    private fun noted(edit: String): Triple<Long, EditAnswer, Map<String, String>>? = sql.query("SELECT rev, answer, marks FROM library_edits WHERE id = ?", listOf(edit)).firstOrNull()?.let {
        Triple((it["rev"] as Number).toLong(), json.decodeFromString(EditAnswer.serializer(), it["answer"] as String), json.decodeFromString(marksSer, it["marks"] as String))
    }

    /** Answers of edits the bridge no longer has. */
    fun forget(waiting: Set<String>) = sql.query("SELECT id FROM library_edits").map { it["id"] as String }.filter { it !in waiting }
        .forEach { sql.exec("DELETE FROM library_edits WHERE id = ?", listOf(it)) }

    companion object {
        /** Among the marks of an edit: it has put the recording into the trash. */
        private const val HIDDEN = "hidden"
        private const val SURE = "1"
        private const val UNSURE = "?"

        // Shown on the web.
        const val GONE = "폰에 없는 녹음입니다"
        const val BACK = "폰에서 되돌린 녹음입니다"
        const val REDONE = "다시 요약되어 할 일 목록이 바뀌었습니다"
    }
}

/** One round: what the web changed comes in, what changed here goes out (WEB_LIBRARY_PLAN §3). */
class LibrarySync(
    private val sql: BackupSql,
    private val remote: LibraryRemote,
    private val edits: WebEdits,
    /** Asked again after the edits. */
    private val scan: () -> LibraryScan,
    private val cache: File,
    /** May so much be sent now? Edited documents, which are few, always go. */
    private val allowed: suspend (Long) -> Boolean = { true },
) {
    /** [before]: what the bridge had when this was made, until it is certain that no edit is left that was made from that. */
    @Serializable private data class Doc(val key: String, val uid: String, val sha: String, val size: Long, val trashed: Boolean, val before: Before? = null)
    @Serializable private data class Before(val sha: String, val trashed: Boolean)
    @Serializable private data class Stored(val device: String = "", val docs: Map<Long, Doc> = emptyMap())

    /** [left]: stopped before the end, or the web changed something meanwhile. */
    data class Result(val sent: Int = 0, val deleted: Int = 0, val left: Boolean = false, val held: Boolean = false)

    /**
     * Did the web see the recording in the trash when it made an edit? [d]: what was made last, [there]: what the bridge has,
     * [key]: the recording as it is now. False only when nothing was changed here since the web got it: it may have been
     * deleted and brought back. An edit can also be made while the round that sends a restored recording is on its way; the
     * bridge then has it as restored, but the edit was made from the trash.
     */
    private fun seenTrashed(d: Doc?, there: String?, key: String?): Boolean? = when {
        d == null || there == null -> null
        there == d.sha && d.trashed -> true
        there == d.sha && d.before == null -> if (d.key == key) false else null
        there == d.sha || there == d.before?.sha -> if (d.before?.trashed == true) true else null
        else -> null
    }

    suspend fun round(goesOn: suspend () -> Boolean = { true }): Result {
        val there = remote.library()
        val before = scan()
        val stored = runCatching { LibraryJson.decodeFromString(Stored.serializer(), cache.readText()) }.getOrNull()?.takeIf { it.device == before.deviceId } ?: Stored(before.deviceId)
        val here = before.entries().associateBy { it.uid }
        val answers = LinkedHashMap<String, Pair<String, EditAnswer>>()
        for (e in there.edits) {
            if (!goesOn()) return Result(left = true)
            val entry = here[e.uid]
            val id = entry?.id
            edits.apply(e, id, seenTrashed(id?.let { stored.docs[it] }, there.docs[e.uid], entry?.key))?.let { answers[e.id] = e.uid to it }
        }
        edits.forget(there.edits.map { it.id }.toSet())

        val waiting = there.edits.map { it.uid }.toSet()
        fun before(id: Long, d: Doc): Before? {
            val sha = there.docs[d.uid] ?: return Before("", false).takeIf { d.uid in waiting }
            val seen = seenTrashed(stored.docs[id]?.takeIf { it.uid == d.uid }, sha, d.key)
            return if (sha == d.sha && (d.trashed || seen == false || d.uid !in waiting)) null else Before(sha, seen == true)
        }

        val now = scan()
        val entries = now.entries()
        val edited = answers.values.map { it.first }.toSet()
        val docs = LinkedHashMap<Long, Doc>()
        val keep = HashSet<String>()
        val ready = HashMap<Long, ByteArray>()
        var readyBytes = 0L
        fun save() = AtomicText.write(cache, LibraryJson.encodeToString(Stored.serializer(), Stored(before.deviceId, stored.docs + docs)))
        val todo = mutableListOf<LibraryScan.Entry>()
        for ((n, e) in entries.withIndex()) {
            if (e.show == LibraryScan.Show.NO) continue
            keep += e.uid
            if (e.show == LibraryScan.Show.LEAVE) continue
            var d = stored.docs[e.id]?.takeIf { it.key == e.key && it.uid == e.uid }
            if (d == null) {
                if (n % 20 == 19) { save(); if (!goesOn()) return Result(left = true) }
                yield()
                val bytes = now.doc(e)?.encode()?.toByteArray() ?: continue
                d = Doc(e.key, e.uid, ReadableSet.sha(bytes), bytes.size.toLong(), e.show == LibraryScan.Show.TRASHED)
                if (readyBytes + bytes.size < KEEP_BYTES) { ready[e.id] = bytes; readyBytes += bytes.size }
            }
            docs[e.id] = d.copy(before = before(e.id, d))
            if (there.docs[e.uid] != d.sha) todo += e
        }
        AtomicText.write(cache, LibraryJson.encodeToString(Stored.serializer(), Stored(before.deviceId, docs)))

        var r = Result()
        for (uid in there.docs.keys - keep) {
            if (!goesOn()) return r.copy(left = true)
            remote.deleteDoc(uid)
            r = r.copy(deleted = r.deleted + 1)
        }
        suspend fun send(list: List<LibraryScan.Entry>): Boolean {
            for (e in list) {
                if (!goesOn()) return false
                val bytes = ready.remove(e.id) ?: now.doc(e)?.encode()?.toByteArray() ?: continue
                remote.putDoc(e.uid, bytes, ReadableSet.sha(bytes))
                r = r.copy(sent = r.sent + 1)
            }
            return true
        }
        val (first, rest) = todo.partition { it.uid in edited }
        if (!send(first)) return r.copy(left = true)
        for ((id, a) in answers) if (!remote.answer(id, a.second)) r = r.copy(left = true)
        if (rest.isEmpty()) return r
        if (!allowed(rest.sumOf { docs.getValue(it.id).size })) return r.copy(held = true)
        return if (send(rest)) r else r.copy(left = true)
    }

    companion object { private const val KEEP_BYTES = 16L * 1024 * 1024 }
}
