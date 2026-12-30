package io.github.stopthinkingman.kirok.data.sources

import androidx.room.withTransaction
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.prefs.SettingsRepository

/**
 * Runs the folder migration once at app start (§3.5). Closed-fail: until the flag is written, detection inserts
 * nothing and auto uploads are refused. A crash mid-way simply re-runs from scratch (one transaction that first
 * clears `watch_sources`).
 */
class SourceMigrator(private val db: AppDatabase, private val settings: SettingsRepository) {
    suspend fun runIfNeeded(nowMs: Long = System.currentTimeMillis()): Boolean {
        val s = settings.current()
        if (s.sourcesMigrated) return false
        db.withTransaction {
            val dao = db.watchSources()
            dao.deleteAll()
            SourceMigration.plan(s, nowMs).forEach { dao.insert(it) }
            val sources = dao.all()
            val rec = db.recordings()
            rec.allRows().forEach { head -> rec.get(head.id)?.let { SourceMigration.backfill(it, sources) }?.let { rec.update(it) } }
        }
        settings.setSourcesMigrated(true)
        return true
    }
}
