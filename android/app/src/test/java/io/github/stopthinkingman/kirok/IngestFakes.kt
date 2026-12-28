package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.ScanLedgerEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import io.github.stopthinkingman.kirok.worker.IngestEngine

/** In-memory detector port: counts every hash and insert so I2 / I5 are observable. */
class FakeIngestPort(
    var sourcesList: List<WatchSourceEntity>,
    var settingsValue: AppSettings,
    var migratedFlag: Boolean = true,
) : IngestEngine.Port {
    var tries: (String, Long) -> Boolean = { _, _ -> true }
    val foundAt = linkedMapOf<Long, Long>()
    val rows = linkedMapOf<Long, RecordingEntity>()
    val ledgerRows = linkedMapOf<String, ScanLedgerEntity>()
    var inserts = 0
    var nextId = 1L

    override suspend fun migrated() = migratedFlag
    override suspend fun sources() = sourcesList
    override suspend fun settings() = settingsValue
    override suspend fun findByUri(uri: String) = rows.values.firstOrNull { it.mediaUri == uri }
    override suspend fun findByLocation(volume: String, relativePath: String, displayName: String, sizeBytes: Long) =
        rows.values.firstOrNull {
            it.relativePath == relativePath && it.displayName == displayName && it.sizeBytes == sizeBytes &&
                (it.volume ?: "external_primary") == volume
        }
    override suspend fun findBySha(sha: String) = rows.values.firstOrNull { it.audioSha256 == sha }
    override suspend fun ledger(uri: String) = ledgerRows[uri]
    override suspend fun putLedger(e: ScanLedgerEntity) { ledgerRows[e.uri] = e }
    override suspend fun insert(e: RecordingEntity): Long {
        inserts++
        val id = nextId++
        rows[id] = e.copy(id = id)
        return id
    }
    /** The rule of the query in `RecordingDao.arrivals`. */
    override suspend fun arrivals(sinceMs: Long) = rows.values.filter {
        it.createdAtMs > sinceMs && it.sourceId != null && it.autoEligible && it.state != RecordingState.SKIPPED && it.state != RecordingState.DETECTED
    }.map { io.github.stopthinkingman.kirok.worker.Arrival(it.mediaUri, it.sourceId, it.durationMs) }
    override fun readAgain(uri: String, lastReadMs: Long) = tries(uri, lastReadMs)
    /** The process ends while the diagnostics of the n-th new row are written. */
    var dieAtFound = 0
    override fun found(id: Long, fileMs: Long) { foundAt[id] = fileMs; if (foundAt.size == dieAtFound) throw Death("found") }
}

class FakeProbe(
    var shaOf: (String) -> String? = { "sha:$it" },
    var mediaTime: (String) -> Long? = { null },
    var duration: (String) -> Long = { 60_000 },
) : IngestEngine.Probe {
    val hashed = mutableListOf<String>()
    val measured = mutableListOf<String>()
    var growing: Set<String> = emptySet()
    var silentOf: (String) -> Boolean? = { false }
    override suspend fun stable(sizes: Map<String, Long>) = sizes.filterValues { it > 0 }.keys - growing
    override suspend fun silent(uri: String, durationMs: Long): Boolean? { measured += uri; return silentOf(uri) }
    override fun durationMs(uri: String) = duration(uri)
    override fun mediaTimeMs(uri: String) = mediaTime(uri)
    override fun hash(uri: String): String? { hashed += uri; return shaOf(uri) }
}

object IngestSamples {
    const val INSTALL = 1_700_000_000_000L // whole second

    fun ms(id: Long, name: String, path: String, addedMs: Long, durationMs: Long = 60_000, modifiedMs: Long? = null, volume: String? = "external_primary") =
        IngestCandidate(
            uri = "content://media/external_primary/audio/media/$id", displayName = name, relativePath = path, volume = volume,
            mimeType = "audio/mp4", sizeBytes = 1000 + id, durationMs = durationMs, dateAddedMs = addedMs, modifiedMs = modifiedMs,
        )

    fun source(id: Long, path: String, cutoff: Long = INSTALL, mode: String = WatchSourceEntity.MODE_WATCH) = WatchSourceEntity(
        id = id, kind = WatchSourceEntity.KIND_MEDIASTORE, mode = mode, volume = "external_primary", relativePath = path,
        displayName = path, cutoffMs = cutoff,
    )

    fun saf(id: Long, tree: String, cutoff: Long = INSTALL) = WatchSourceEntity(
        id = id, kind = WatchSourceEntity.KIND_SAF, treeUri = tree, displayName = "SAF", cutoffMs = cutoff,
    )

    val settings = AppSettings(consentGiven = true, installTimestampMs = INSTALL)
}
