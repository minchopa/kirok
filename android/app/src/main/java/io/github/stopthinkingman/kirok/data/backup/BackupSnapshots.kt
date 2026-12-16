package io.github.stopthinkingman.kirok.data.backup

import java.time.Instant

/** Assembles a snapshot manifest from exported units and globals (§2.2). Pure; shared by PC and file backups. */
object BackupSnapshots {
    fun manifest(
        units: List<UnitRef>,
        globals: BackupGlobals,
        device: DeviceInfo,
        nowMs: Long,
        random: ByteArray,
        snapshotId: String = BackupFormat.snapshotId(nowMs, random),
    ): SnapshotManifest {
        val sorted = units.sortedBy { it.key }
        return SnapshotManifest(
            snapshotId = snapshotId,
            createdAt = Instant.ofEpochMilli(nowMs).toString().let { if (it.length > 20) it.substring(0, 19) + "Z" else it },
            device = device,
            includesAudio = sorted.any { it.audio != null },
            counts = BackupCounts(
                recordings = sorted.count { !it.tombstone },
                tombstones = sorted.count { it.tombstone },
                audio = sorted.count { it.audio != null },
                photos = sorted.sumOf { it.photos.size },
            ),
            units = sorted,
            globals = globals,
        )
    }

    /** Every recording exported from scratch (file backups, first PC backup, weekly self-heal). */
    fun exportAll(exporter: BackupExporter, settings: Map<String, kotlinx.serialization.json.JsonPrimitive>?): Pair<List<ExportedUnit>, BackupGlobals> {
        val units = exporter.recordingIds().mapNotNull { exporter.exportUnit(it) }
        if (exporter.failed.isNotEmpty()) throw BackupException.ExportFailed()
        return units to exporter.exportGlobals(settings)
    }
}
