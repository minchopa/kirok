package io.github.stopthinkingman.kirok.data.sources

import io.github.stopthinkingman.kirok.data.db.WatchSourceDao
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Cut-off presets and the I4 rule (V3_PLAUD_PLAN.md §4.1, §4.4). */
object CutoffPolicy {
    /** A cut-off this far behind "now" is a past cut-off (= potential bulk billing) and needs confirmation. */
    const val GRACE_MS = 60_000L
    private const val DAY = 86_400_000L

    fun forPreset(preset: String, nowMs: Long, customDate: LocalDate? = null, zone: ZoneId = ZoneId.systemDefault()): Long =
        when (preset) {
            WatchSourceEntity.PRESET_D7 -> Math.floorDiv(nowMs - 7 * DAY, 60_000L) * 60_000L
            WatchSourceEntity.PRESET_D30 -> Math.floorDiv(nowMs - 30 * DAY, 60_000L) * 60_000L
            WatchSourceEntity.PRESET_CUSTOM -> requireNotNull(customDate) { "date required" }.atStartOfDay(zone).toInstant().toEpochMilli()
            else -> nowMs
        }

    fun isPast(cutoffMs: Long, nowMs: Long): Boolean = cutoffMs < nowMs - GRACE_MS

    /** I4: a past cut-off is only stored with the confirmation timestamp from the count/cost sheet. */
    fun check(source: WatchSourceEntity, previousCutoffMs: Long?, nowMs: Long) {
        val movedEarlier = previousCutoffMs == null || source.cutoffMs < previousCutoffMs
        if (movedEarlier && isPast(source.cutoffMs, nowMs) && source.cutoffConfirmedAtMs == null) {
            throw PastCutoffNotConfirmed(source.cutoffMs)
        }
    }

    fun label(cutoffMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(cutoffMs).atZone(zone)
        return "%d월 %d일 %02d:%02d 이후".format(t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }
}

class PastCutoffNotConfirmed(val cutoffMs: Long) : IllegalArgumentException("past cut-off needs count/cost confirmation")
class SourceOverlap(val existing: WatchSourceEntity) : IllegalArgumentException("이미 등록된 폴더에 포함됩니다")

/**
 * Registered folders. All writes pass [CutoffPolicy.check] (I4). Removing a folder keeps its permission while live
 * recordings still play from it ([hasLiveRecordings]); [releaseTree] is called once nothing needs it.
 */
class WatchSourceRepository(
    private val dao: WatchSourceDao,
    private val hasLiveRecordings: suspend (sourceId: Long, treeUri: String?) -> Boolean = { _, _ -> false },
    private val releaseTree: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun observe() = dao.observeAll()
    suspend fun all() = dao.all()
    suspend fun active() = dao.all().filter { it.removedAtMs == null }

    suspend fun register(source: WatchSourceEntity): Long {
        val now = clock()
        CutoffPolicy.check(source, previousCutoffMs = null, nowMs = now)
        val existing = active()
        if (source.kind == WatchSourceEntity.KIND_MEDIASTORE && source.relativePath != null && !source.isExclude) {
            existing.firstOrNull {
                it.kind == WatchSourceEntity.KIND_MEDIASTORE && !it.isExclude &&
                    SourceRules.sameVolume(it.volume, source.volume) && it.relativePath.equals(source.relativePath, true)
            }?.let { throw SourceOverlap(it) }
        }
        if (source.treeUri != null) existing.firstOrNull { it.treeUri == source.treeUri }?.let { throw SourceOverlap(it) }
        return dao.insert(source.copy(createdAtMs = now))
    }

    suspend fun update(source: WatchSourceEntity) {
        val prev = dao.get(source.id) ?: return
        CutoffPolicy.check(source, previousCutoffMs = prev.cutoffMs, nowMs = clock())
        dao.update(source)
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) {
        val prev = dao.get(id) ?: return
        dao.update(prev.copy(enabled = enabled))
    }

    /** "등록 해제": paused + removed; the row (and tree grant) stays while recordings still use the tree. */
    suspend fun remove(id: Long) {
        val prev = dao.get(id) ?: return
        if (hasLiveRecordings(id, prev.treeUri)) {
            dao.update(prev.copy(enabled = false, removedAtMs = clock()))
        } else {
            prev.treeUri?.let(releaseTree)
            dao.delete(id)
        }
    }

    suspend fun recordScan(id: Long, error: String?) {
        val prev = dao.get(id) ?: return
        dao.update(prev.copy(lastScanMs = clock(), lastError = error))
    }
}
