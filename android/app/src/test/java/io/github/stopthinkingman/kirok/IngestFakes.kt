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
    val rows = linkedMapOf<Long, RecordingEntity>()
    val ledgerRows = linkedMapOf<String, ScanLedgerEntity>()
    var inserts = 0
    private var nextId = 1L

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
    override suspend fun transition(id: Long, to: RecordingState, reason: String?) {
        rows[id] = rows.getValue(id).copy(state = to, stateReason = reason ?: rows.getValue(id).stateReason)
    }
}

class FakeProbe(
    var shaOf: (String) -> String? = { "sha:$it" },
    var mediaTime: (String) -> Long? = { null },
    var duration: (String) -> Long = { 60_000 },
) : IngestEngine.Probe {
    val hashed = mutableListOf<String>()
    override suspend fun stable(sizes: Map<String, Long>) = sizes.filterValues { it > 0 }.keys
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
