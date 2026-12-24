package io.github.stopthinkingman.kirok.data.guess

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.correct.CorrectRules
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.CorrectionGuessEntity
import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveTranscript
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.data.transcript.TextCause
import io.github.stopthinkingman.kirok.data.transcript.TextChangeHook
import io.github.stopthinkingman.kirok.data.transcript.TranscriptEditor
import io.github.stopthinkingman.kirok.network.bridge.CorrectionWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The "추측 보정" store (M2). The ONLY reader/writer of `correction_guesses` besides the review screen: transcript,
 * search, summaries, Ask, export and PC delivery never read it, so a pending or rejected guess cannot leak anywhere.
 *
 * Life of one row:
 * - PENDING is shown only while `sourceHash` equals the hash of the utterance's current text. When an accept changes
 *   that text, every PENDING row the user did not decide is moved to the new text (its occurrence found again, `nth` and
 *   `sourceHash` updated); only rows whose place overlapped an applied guess or cannot be found again are deleted. When
 *   the user changes the text (edit, find & replace, 원래대로) all PENDING rows of the utterance are deleted and
 *   glossary ones are generated again from the new text (`ai` ones are not).
 * - REJECTED stays and only that one row is decided (M2.1): other PENDING rows of the same pair stay. The pair
 *   (fromText, toText) is not generated again for that utterance, but rows already pending are kept.
 * - ACCEPTED stays; when the user edits or reverts that utterance it becomes REJECTED (not asked again).
 * - A decided row (ACCEPTED/REJECTED) no longer points at an occurrence: its `nth` is set to `-id`, so decided rows
 *   never collide with each other or with new PENDING rows on the unique index.
 */
class GuessStore internal constructor(
    private val sql: BackupSql,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineContext = EmptyCoroutineContext,
    private val pendingFlow: (Long) -> Flow<List<CorrectionGuessEntity>> = { emptyFlow() },
) {
    constructor(db: AppDatabase) : this(RoomBackupSql(db), System::currentTimeMillis, Dispatchers.IO, { db.correctionGuesses().observePending(it) })

    private val json = Json { ignoreUnknownKeys = true }

    /** The app's transcript editor: every text change goes through [onTextChanged] in the same transaction. */
    val editor = TranscriptEditor(sql, clock, TextChangeHook { rid, ws, cause -> onTextChanged(rid, ws, cause) }, io)

    fun observePending(recordingId: Long): Flow<List<CorrectionGuessEntity>> = pendingFlow(recordingId)

    /** Glossary guesses of the given utterances (null = all) from their current text. Idempotent. */
    suspend fun refreshGlossary(recordingId: Long, wordStarts: Set<Int>? = null) = withContext(io) {
        sql.tx { refreshNow(recordingId, wordStarts) }
    }

    /** What one accept applied: the count, and each applied guess's pair, kind and source (for 단어 등록 추천). */
    data class AcceptResult(val count: Int, val applied: List<CorrectRules.Applied>)

    /** Accepts guesses. One transaction, one `transcriptRev` step. */
    suspend fun accept(recordingId: Long, ids: Collection<Long>): AcceptResult = withContext(io) {
        sql.tx { acceptNow(recordingId, ids) }
    }

    /**
     * Stores the AI candidates of one batch (M3) in one transaction. [sentHashes] = wordStart → hash of the text that
     * was sent; [items] = wordStart → validated candidates. Per utterance:
     * - the recording is gone or deleted → nothing;
     * - its text changed since sending → its results are dropped;
     * - otherwise its PENDING `ai` rows are replaced (REJECTED / ACCEPTED rows stay), skipping pairs already rejected
     *   at that utterance and places a PENDING glossary guess already proposes the same way.
     * Returns the number of guesses stored.
     */
    suspend fun putAi(recordingId: Long, sentHashes: Map<Int, String>, items: Map<Int, List<CorrectionWire>>): Int = withContext(io) {
        sql.tx { putAiNow(recordingId, sentHashes, items) }
    }

    internal fun putAiNow(recordingId: Long, sentHashes: Map<Int, String>, items: Map<Int, List<CorrectionWire>>): Int {
        val rec = sql.query("SELECT deletedAtMs FROM recordings WHERE id = ?", listOf(recordingId)).firstOrNull() ?: return 0
        if (rec["deletedAtMs"] != null) return 0
        val eff = effective(recordingId)?.associateBy { it.wordStart } ?: return 0
        val rejected = sql.query(
            "SELECT wordStart, fromText, toText FROM correction_guesses WHERE recordingId = ? AND status = 'REJECTED'", listOf(recordingId),
        ).map { Triple((it["wordStart"] as Number).toInt(), it["fromText"] as String, it["toText"] as String) }.toSet()
        val now = clock()
        var stored = 0
        for ((ws, sentHash) in sentHashes) {
            val u = eff[ws] ?: continue
            val h = GuessRules.hash(u.text)
            if (h != sentHash) continue
            sql.exec(
                "DELETE FROM correction_guesses WHERE recordingId = ? AND wordStart = ? AND status = 'PENDING' AND source = ?",
                listOf(recordingId, ws.toLong(), GuessRules.SOURCE_AI),
            )
            val glossaryKeys = pendingRows(recordingId, setOf(ws), GuessRules.SOURCE_GLOSSARY)
                .filter { it.sourceHash == h }.map { Triple(it.fromText, it.toText, it.nth) }.toSet()
            for (g in CorrectRules.expand(ws, u.text, items[ws].orEmpty())) {
                if (Triple(ws, g.from, g.to) in rejected) continue
                if (Triple(g.from, g.to, g.nth) in glossaryKeys) continue
                val ok = runCatching {
                    sql.insert(
                        "correction_guesses",
                        mapOf(
                            "recordingId" to recordingId, "wordStart" to ws.toLong(), "fromText" to g.from, "toText" to g.to,
                            "nth" to g.nth.toLong(), "source" to GuessRules.SOURCE_AI, "kind" to g.kind, "confidence" to g.confidence,
                            "reason" to g.reason, "sourceHash" to h, "status" to CorrectionGuessEntity.STATUS_PENDING, "createdAtMs" to now,
                        ),
                    )
                }.isSuccess
                if (ok) stored++
            }
        }
        return stored
    }

    /** Rejects guesses; the transcript (and `transcriptRev`) does not change. */
    suspend fun reject(recordingId: Long, ids: Collection<Long>) = withContext(io) {
        sql.tx { rejectNow(recordingId, ids) }
    }

    // ---- inside a transaction

    internal fun refreshNow(recordingId: Long, wordStarts: Set<Int>?) {
        val eff = effective(recordingId)
        if (eff == null) {
            sql.exec("DELETE FROM correction_guesses WHERE recordingId = ? AND status = 'PENDING' AND source = 'glossary'", listOf(recordingId))
            return
        }
        if (wordStarts == null) {
            // Utterances that no longer exist (re-transcribed): their pending glossary rows go.
            val live = eff.map { it.wordStart }.toSet()
            pendingRows(recordingId, null, GuessRules.SOURCE_GLOSSARY).filter { it.wordStart !in live }.forEach { delete(it.id) }
        }
        val terms = glossaryTerms()
        val rejected = sql.query(
            "SELECT wordStart, fromText, toText FROM correction_guesses WHERE recordingId = ? AND status = 'REJECTED'", listOf(recordingId),
        ).map { Triple((it["wordStart"] as Number).toInt(), it["fromText"] as String, it["toText"] as String) }.toSet()
        val now = clock()
        for (u in eff) {
            if (wordStarts != null && u.wordStart !in wordStarts) continue
            val h = GuessRules.hash(u.text)
            val candidates = if (terms.isEmpty()) emptyList() else GuessRules.fromGlossary(u.text, terms)
            // An existing row stays while the glossary still proposes it, even when the same pair was rejected at another
            // place; a rejected pair is only never generated again.
            val candidateKeys = candidates.map { Triple(it.from, it.to, it.nth) }.toSet()
            val existing = pendingRows(recordingId, setOf(u.wordStart), GuessRules.SOURCE_GLOSSARY)
            val kept = HashSet<Triple<String, String, Int>>()
            for (e in existing) {
                val k = Triple(e.fromText, e.toText, e.nth)
                if (e.sourceHash == h && k in candidateKeys && kept.add(k)) continue
                delete(e.id)
            }
            for (g in candidates) {
                if (Triple(u.wordStart, g.from, g.to) in rejected) continue
                if (Triple(g.from, g.to, g.nth) in kept) continue
                sql.insert(
                    "correction_guesses",
                    mapOf(
                        "recordingId" to recordingId, "wordStart" to u.wordStart.toLong(), "fromText" to g.from, "toText" to g.to,
                        "nth" to g.nth.toLong(), "source" to GuessRules.SOURCE_GLOSSARY, "sourceHash" to h,
                        "status" to CorrectionGuessEntity.STATUS_PENDING, "createdAtMs" to now,
                    ),
                )
            }
        }
    }

    /** [TextChangeHook]: the text of [wordStarts] changed (inside the editor's transaction). */
    internal fun onTextChanged(recordingId: Long, wordStarts: Set<Int>, cause: TextCause) {
        if (wordStarts.isEmpty()) return
        val now = clock()
        // ACCEPT: acceptNow already moved (or deleted) the undecided PENDING rows of these utterances to the new text.
        if (cause != TextCause.ACCEPT) for (chunk in wordStarts.chunked(CHUNK)) {
            val ph = chunk.joinToString(",") { "?" }
            sql.exec("DELETE FROM correction_guesses WHERE recordingId = ? AND status = 'PENDING' AND wordStart IN ($ph)", listOf(recordingId) + chunk)
            sql.exec(
                "UPDATE correction_guesses SET status = 'REJECTED', decidedAtMs = ? WHERE recordingId = ? AND status = 'ACCEPTED' AND wordStart IN ($ph)",
                listOf(now, recordingId) + chunk,
            )
        }
        refreshNow(recordingId, wordStarts)
    }

    internal fun acceptNow(recordingId: Long, ids: Collection<Long>): AcceptResult {
        val none = AcceptResult(0, emptyList())
        val rows = byIds(recordingId, ids).filter { it.status == CorrectionGuessEntity.STATUS_PENDING }
        if (rows.isEmpty()) return none
        val eff = effective(recordingId)?.associateBy { it.wordStart } ?: return none
        val texts = HashMap<Int, String>()
        val origins = HashMap<Int, String>()
        val accepted = mutableListOf<Long>()
        val moves = HashMap<Int, Pair<String, List<Pair<GuessRules.Span, String>>>>() // ws → (old text, applied spans)
        for ((ws, list) in rows.groupBy { it.wordStart }) {
            val u = eff[ws] ?: continue
            val h = GuessRules.hash(u.text)
            val fresh = list.filter { it.sourceHash == h } // a guess made for another text is never applied
            val applied = GuessRules.apply(u.text, fresh.map { GuessRules.Guess(it.id, it.fromText, it.toText, it.nth) })
            if (applied.appliedIds.isEmpty() || applied.text == u.text) continue
            texts[ws] = applied.text
            origins[ws] = GuessRules.originOf(fresh.filter { it.id in applied.appliedIds }.map { it.source })
            accepted += applied.appliedIds
            moves[ws] = u.text to fresh.filter { it.id in applied.appliedIds }.mapNotNull { g ->
                GuessRules.locate(u.text, g.fromText, g.nth)?.let { it to g.toText }
            }
        }
        if (accepted.isEmpty()) return none
        val now = clock()
        for (chunk in accepted.chunked(CHUNK)) {
            sql.exec(
                "UPDATE correction_guesses SET status = 'ACCEPTED', decidedAtMs = ?, nth = -id WHERE id IN (${chunk.joinToString(",") { "?" }})",
                listOf<Any?>(now) + chunk,
            )
        }
        // Undecided PENDING rows of these utterances follow the text (the hook does not delete them for ACCEPT); then the
        // hook refreshes glossary guesses, which keeps the moved ones and adds new places.
        for ((ws, m) in moves) movePending(recordingId, ws, m.first, texts.getValue(ws), m.second)
        editor.applyTextsNow(recordingId, texts, origins)
        val byId = rows.associateBy { it.id }
        return AcceptResult(accepted.size, accepted.mapNotNull { byId[it] }.map { CorrectRules.Applied(it.fromText, it.toText, it.kind, it.source) })
    }

    /**
     * Only the rows the user rejected are decided (M2.1): the same pair at other places of the utterance stays pending, so
     * no guess disappears without the user pressing something. The pair is not generated again for the utterance.
     */
    internal fun rejectNow(recordingId: Long, ids: Collection<Long>) {
        val rows = byIds(recordingId, ids).filter { it.status == CorrectionGuessEntity.STATUS_PENDING }
        val now = clock()
        for (r in rows) {
            sql.exec("UPDATE correction_guesses SET status = 'REJECTED', decidedAtMs = ?, nth = -id WHERE id = ?", listOf(now, r.id))
        }
    }

    /**
     * Moves the undecided PENDING rows of one utterance from [oldText] to [newText] after the [applied] spans (old-text
     * span → replacement) were replaced. A row whose place overlaps an applied span, or whose `fromText` is not found
     * at the shifted place as the same-order occurrence, is deleted.
     */
    private fun movePending(recordingId: Long, ws: Int, oldText: String, newText: String, applied: List<Pair<GuessRules.Span, String>>) {
        val oldHash = GuessRules.hash(oldText)
        val newHash = GuessRules.hash(newText)
        val rows = sql.query(
            "SELECT * FROM correction_guesses WHERE recordingId = ? AND wordStart = ? AND status = 'PENDING' ORDER BY id",
            listOf(recordingId, ws.toLong()),
        ).map(::row)
        val moved = mutableListOf<Pair<Long, Int>>()
        for (r in rows) {
            val span = if (r.sourceHash == oldHash) GuessRules.locate(oldText, r.fromText, r.nth) else null
            val nth = span?.let { GuessRules.shiftedNth(newText, r.fromText, it, applied) }
            if (nth == null) delete(r.id) else moved += r.id to nth
        }
        // Two steps so no intermediate state collides on the unique index (-id never equals another row's nth).
        for ((id, _) in moved) sql.exec("UPDATE correction_guesses SET nth = -id WHERE id = ?", listOf(id))
        for ((id, nth) in moved) {
            val ok = runCatching {
                sql.exec("UPDATE correction_guesses SET nth = ?, sourceHash = ? WHERE id = ?", listOf(nth.toLong(), newHash, id))
            }.isSuccess
            if (!ok) delete(id)
        }
    }

    // ---- reads

    private fun effective(recordingId: Long): List<EffectiveUtterance>? {
        val js = sql.query("SELECT transcriptJson FROM recordings WHERE id = ?", listOf(recordingId)).firstOrNull()?.get("transcriptJson") as? String
            ?: return null
        val t = runCatching { json.decodeFromString(Transcript.serializer(), js) }.getOrNull() ?: return null
        return EffectiveTranscript.build(t, TranscriptEditor.edits(sql, recordingId).values.toList())
    }

    private fun glossaryTerms(): List<Pair<String, List<String>>> =
        sql.query("SELECT term, misheard FROM glossary_terms ORDER BY id").mapNotNull { r ->
            val term = r["term"] as? String ?: return@mapNotNull null
            val e = GlossaryTermEntity(term = term, misheard = r["misheard"] as? String)
            GlossaryRules.misheard(e).takeIf { it.isNotEmpty() }?.let { term to it }
        }

    private fun pendingRows(recordingId: Long, wordStarts: Set<Int>?, source: String): List<CorrectionGuessEntity> =
        sql.query(
            "SELECT * FROM correction_guesses WHERE recordingId = ? AND status = 'PENDING' AND source = ? ORDER BY wordStart, id",
            listOf(recordingId, source),
        ).map(::row).filter { wordStarts == null || it.wordStart in wordStarts }

    private fun byIds(recordingId: Long, ids: Collection<Long>): List<CorrectionGuessEntity> =
        ids.distinct().chunked(CHUNK).flatMap { chunk ->
            sql.query(
                "SELECT * FROM correction_guesses WHERE recordingId = ? AND id IN (${chunk.joinToString(",") { "?" }})",
                listOf<Any?>(recordingId) + chunk,
            ).map(::row)
        }

    private fun delete(id: Long) = sql.exec("DELETE FROM correction_guesses WHERE id = ?", listOf(id))

    /** First words of utterances with a guess the user decided or asked the AI for; open glossary guesses are made again anyway. */
    fun fixedUtterances(recordingId: Long): Set<Int> = sql.query(
        "SELECT DISTINCT wordStart AS w FROM correction_guesses WHERE recordingId = ? AND NOT (status = 'PENDING' AND source = 'glossary')", listOf(recordingId),
    ).map { (it["w"] as Number).toInt() }.toSet()

    /**
     * The utterance at [part] has another text or belongs to the one at [into] now (speakers separated again). Open guesses
     * were made for the text before. Decided ones only keep a pair from being proposed again: they move along.
     */
    fun rejoined(recordingId: Long, part: Int, into: Int) {
        sql.exec("DELETE FROM correction_guesses WHERE recordingId = ? AND wordStart = ? AND status = 'PENDING'", listOf(recordingId, part))
        if (part <= into) return
        // The same pair may have been decided in both parts: once is enough.
        sql.exec("UPDATE OR IGNORE correction_guesses SET wordStart = ? WHERE recordingId = ? AND wordStart = ?", listOf(into, recordingId, part))
        sql.exec("DELETE FROM correction_guesses WHERE recordingId = ? AND wordStart = ?", listOf(recordingId, part))
    }

    companion object {
        private const val CHUNK = 500

        internal fun row(r: SqlRow) = CorrectionGuessEntity(
            id = (r["id"] as Number).toLong(),
            recordingId = (r["recordingId"] as Number).toLong(),
            wordStart = (r["wordStart"] as Number).toInt(),
            fromText = r["fromText"] as String,
            toText = r["toText"] as String,
            nth = (r["nth"] as Number).toInt(),
            source = r["source"] as String,
            kind = r["kind"] as? String,
            confidence = r["confidence"] as? String,
            reason = r["reason"] as? String,
            sourceHash = r["sourceHash"] as String,
            status = r["status"] as String,
            createdAtMs = (r["createdAtMs"] as Number).toLong(),
            decidedAtMs = (r["decidedAtMs"] as? Number)?.toLong(),
        )

        /** What the review screen shows: PENDING rows made for the utterance's CURRENT text, in text order. */
        fun visible(pending: List<CorrectionGuessEntity>, eff: List<EffectiveUtterance>): List<CorrectionGuessEntity> {
            val hashes = eff.associate { it.wordStart to GuessRules.hash(it.text) }
            val order = eff.mapIndexed { i, u -> u.wordStart to i }.toMap()
            return pending.filter { it.status == CorrectionGuessEntity.STATUS_PENDING && hashes[it.wordStart] == it.sourceHash }
                .sortedWith(compareBy({ order[it.wordStart] ?: Int.MAX_VALUE }, { it.nth }, { it.id }))
        }
    }
}
