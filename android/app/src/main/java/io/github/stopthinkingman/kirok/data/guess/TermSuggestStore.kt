package io.github.stopthinkingman.kirok.data.guess

import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.RoomBackupSql
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.db.TermSuggestionEntity
import io.github.stopthinkingman.kirok.data.glossary.GlossaryFull
import io.github.stopthinkingman.kirok.data.glossary.GlossaryRules
import io.github.stopthinkingman.kirok.data.glossary.GlossaryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * "단어 등록 추천" (M2): pairs seen in manual corrections, registered in the glossary only when the user taps [등록].
 * No recording id is kept, and the pairs are never logged.
 */
class TermSuggestStore internal constructor(
    private val sql: BackupSql,
    /** Saves one glossary entry exactly like `GlossaryStore.save` (throws [GlossaryFull] past the cap). */
    private val saveTerm: suspend (GlossaryTermEntity) -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineContext = EmptyCoroutineContext,
    private val flow: () -> Flow<List<TermSuggestionEntity>> = { emptyFlow() },
) {
    constructor(db: AppDatabase, glossary: GlossaryStore) :
        this(RoomBackupSql(db), { glossary.save(it) }, System::currentTimeMillis, Dispatchers.IO, { db.termSuggestions().observe() })

    sealed interface AddResult {
        data object Added : AddResult
        data object Missing : AddResult
        data object TooManyMisheard : AddResult
        data class Full(val message: String) : AddResult
    }

    fun observe(): Flow<List<TermSuggestionEntity>> = flow()

    /**
     * Records the pairs of one correction. Returns the pairs that became visible by this call (the snackbar asks
     * about the first). Skips unacceptable pairs and pairs the glossary already has; REJECTED/ADDED rows only count.
     */
    suspend fun note(pairs: List<TermSuggestRules.Pair2>, source: String): List<TermSuggestionEntity> = withContext(io) {
        sql.tx { noteNow(pairs, source) }
    }

    internal fun noteNow(pairs: List<TermSuggestRules.Pair2>, source: String): List<TermSuggestionEntity> {
        val now = clock()
        val shown = mutableListOf<TermSuggestRules.Pair2>()
        for (raw in pairs.map { TermSuggestRules.Pair2(it.misheard.trim(), it.term.trim()) }.distinct()) {
            if (!TermSuggestRules.acceptable(raw)) continue
            if (inGlossary(raw)) continue
            val ex = byPair(raw.term, raw.misheard)
            if (ex == null) {
                sql.insert(
                    "term_suggestions",
                    mapOf(
                        "term" to raw.term, "misheard" to raw.misheard, "source" to source, "count" to 1L,
                        "status" to TermSuggestionEntity.STATUS_PENDING, "createdAtMs" to now, "updatedAtMs" to now,
                    ),
                )
                if (TermSuggestRules.visible(source, 1)) shown += raw
            } else {
                // Only the count and the time change (REJECTED / ADDED stay as they are).
                val count = ex.count + 1
                sql.exec("UPDATE term_suggestions SET count = ?, updatedAtMs = ? WHERE id = ?", listOf(count.toLong(), now, ex.id))
                if (ex.status == TermSuggestionEntity.STATUS_PENDING && !TermSuggestRules.visible(ex.source, ex.count) &&
                    TermSuggestRules.visible(ex.source, count)
                ) shown += raw
            }
        }
        trimPending()
        return shown.mapNotNull { p -> byPair(p.term, p.misheard)?.takeIf { it.status == TermSuggestionEntity.STATUS_PENDING } }
    }

    /** Registers the pair in the glossary (adds the mis-hearing to an existing term, at most 5). */
    suspend fun add(id: Long): AddResult = withContext(io) {
        val s = get(id) ?: return@withContext AddResult.Missing
        val cur = sql.query("SELECT * FROM glossary_terms WHERE term = ?", listOf(s.term)).firstOrNull()?.let(::glossaryRow)
        val entry = if (cur != null) {
            val mis = GlossaryRules.misheard(cur)
            if (s.misheard in mis) null
            else {
                if (mis.size >= GlossaryRules.MAX_MISHEARD) return@withContext AddResult.TooManyMisheard
                GlossaryRules.clean(cur.term, mis + s.misheard, cur.note, cur.pinned, cur.id, cur.createdAtMs)
            }
        } else {
            GlossaryRules.clean(s.term, listOf(s.misheard), null, false) ?: return@withContext AddResult.Missing
        }
        if (entry != null) {
            try {
                saveTerm(entry)
            } catch (e: GlossaryFull) {
                return@withContext AddResult.Full(e.message.orEmpty())
            }
        }
        // In a transaction so Room's observers (the 추천 group) see the change when it ends.
        sql.tx { sql.exec("UPDATE term_suggestions SET status = 'ADDED', updatedAtMs = ? WHERE id = ?", listOf(clock(), id)) }
        AddResult.Added
    }

    suspend fun reject(id: Long) = withContext(io) {
        sql.tx { sql.exec("UPDATE term_suggestions SET status = 'REJECTED', updatedAtMs = ? WHERE id = ? AND status = 'PENDING'", listOf(clock(), id)) }
    }

    internal fun get(id: Long): TermSuggestionEntity? =
        sql.query("SELECT * FROM term_suggestions WHERE id = ?", listOf(id)).firstOrNull()?.let(::row)

    private fun byPair(term: String, misheard: String): TermSuggestionEntity? =
        sql.query("SELECT * FROM term_suggestions WHERE term = ? AND misheard = ?", listOf(term, misheard)).firstOrNull()?.let(::row)

    private fun inGlossary(p: TermSuggestRules.Pair2): Boolean {
        val g = sql.query("SELECT * FROM glossary_terms WHERE term = ?", listOf(p.term)).firstOrNull()?.let(::glossaryRow) ?: return false
        return p.misheard in GlossaryRules.misheard(g)
    }

    /** At most [MAX_PENDING] PENDING rows: the oldest go first. */
    private fun trimPending() {
        val ids = sql.query("SELECT id FROM term_suggestions WHERE status = 'PENDING' ORDER BY createdAtMs DESC, id DESC")
            .map { (it["id"] as Number).toLong() }
        for (id in ids.drop(MAX_PENDING)) sql.exec("DELETE FROM term_suggestions WHERE id = ?", listOf(id))
    }

    companion object {
        const val MAX_PENDING = 50
        const val TOO_MANY_MISHEARD = "잘못 들린 표기는 5개까지입니다"

        /** The 용어집 "추천 N" group: visible PENDING rows, newest first. */
        fun shown(rows: List<TermSuggestionEntity>): List<TermSuggestionEntity> =
            rows.filter { it.status == TermSuggestionEntity.STATUS_PENDING && TermSuggestRules.visible(it.source, it.count) }
                .sortedWith(compareByDescending<TermSuggestionEntity> { it.updatedAtMs }.thenByDescending { it.id })

        private fun row(r: SqlRow) = TermSuggestionEntity(
            id = (r["id"] as Number).toLong(),
            term = r["term"] as String,
            misheard = r["misheard"] as String,
            source = r["source"] as String,
            count = (r["count"] as Number).toInt(),
            status = r["status"] as String,
            createdAtMs = (r["createdAtMs"] as Number).toLong(),
            updatedAtMs = (r["updatedAtMs"] as Number).toLong(),
        )

        private fun glossaryRow(r: SqlRow) = GlossaryTermEntity(
            id = (r["id"] as Number).toLong(),
            term = r["term"] as String,
            misheard = r["misheard"] as? String,
            note = r["note"] as? String,
            pinned = ((r["pinned"] as? Number)?.toLong() ?: 0L) != 0L,
            createdAtMs = (r["createdAtMs"] as? Number)?.toLong() ?: 0L,
        )
    }
}
