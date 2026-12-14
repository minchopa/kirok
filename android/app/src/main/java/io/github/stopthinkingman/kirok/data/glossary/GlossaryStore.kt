package io.github.stopthinkingman.kirok.data.glossary

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.GlossaryTermEntity
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository

class GlossaryFull : IllegalStateException("용어집은 최대 ${GlossaryRules.MAX_TERMS}개입니다")

/** Glossary storage (§6.6). Changing it never re-transcribes anything: new transcriptions use it. */
class GlossaryStore(private val db: AppDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val dao get() = db.glossary()

    fun observe() = dao.observeAll()
    suspend fun all() = dao.all()

    /** Adds or updates (same term → updated in place). Throws [GlossaryFull] when a new term passes the cap. */
    suspend fun save(e: GlossaryTermEntity): Long = db.withTransaction {
        val existing = if (e.id != 0L) e else dao.byTerm(e.term)?.let { e.copy(id = it.id, createdAtMs = it.createdAtMs) } ?: e
        if (existing.id != 0L) {
            // Renaming onto another existing term would break the unique index: merge into that one instead.
            val clash = dao.byTerm(existing.term)
            if (clash != null && clash.id != existing.id) {
                dao.delete(existing.id)
                dao.update(existing.copy(id = clash.id, createdAtMs = clash.createdAtMs))
                return@withTransaction clash.id
            }
            dao.update(existing)
            return@withTransaction existing.id
        }
        if (dao.count() >= GlossaryRules.MAX_TERMS) throw GlossaryFull()
        dao.insert(existing.copy(createdAtMs = clock()))
    }

    suspend fun delete(id: Long) = dao.delete(id)

    /** Bulk paste / import: new terms only up to the cap. Returns (added, skipped). */
    suspend fun addAll(items: List<GlossaryTermEntity>): Pair<Int, Int> = db.withTransaction {
        var added = 0
        var skipped = 0
        val now = clock()
        for ((i, e) in items.withIndex()) {
            val cur = dao.byTerm(e.term)
            if (cur != null) {
                val merged = GlossaryRules.encodeMisheard(GlossaryRules.misheard(cur) + GlossaryRules.misheard(e), cur.term)
                dao.update(cur.copy(misheard = merged, note = cur.note ?: e.note))
                continue
            }
            if (dao.count() >= GlossaryRules.MAX_TERMS) { skipped++; continue }
            if (dao.insert(e.copy(id = 0, createdAtMs = now + i)) > 0) added++
        }
        added to skipped
    }

    /** One-shot v2 vocabulary → glossary (§7.3 ③); retried next start on failure. */
    suspend fun migrateIfNeeded(settings: SettingsRepository) {
        val s = settings.current()
        if (s.glossaryMigrated) return
        db.withTransaction {
            GlossaryRules.fromVocabulary(s.vocabulary, clock()).forEach { dao.insert(it) }
        }
        settings.setGlossaryMigrated(true)
    }
}
