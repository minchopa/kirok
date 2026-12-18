package io.github.stopthinkingman.kirok.data.backup

import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Restore staging under [root] (BACKUP_PLAN §6.4), free of Android types.
 *
 * Every run gets a directory the app names itself (`incoming-<uuid>`): a snapshot id from a backup never becomes a
 * path, so a hostile or damaged manifest cannot point a delete at app data. The id lives in a [MARKER] file inside,
 * regex-checked whenever it is read back.
 *
 * Files are staged in two passes: pass 1 verifies the whole archive and learns the manifest, pass 2 extracts only what
 * that manifest references, within a byte budget and a free-space reserve. Any failure removes the staging directory.
 */
class RestoreStaging(
    val root: File,
    private val freeSpace: () -> Long = { root.usableSpace },
    private val reserveBytes: Long = MIN_FREE_BYTES,
    private val checkEvery: Long = 4L * 1024 * 1024,
) {
    // usableSpace of a missing directory is 0: a first restore on a fresh install must not read as "disk full".
    init { root.mkdirs() }

    companion object {
        const val MARKER = "snapshot_id"
        const val PREFIX = "incoming-"
        /** Kept free on the device while extracting (the DB, photos and the OS need room after the restore). */
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
    }

    class Extracted(val dir: File, val manifest: SnapshotManifest, val audio: Set<String>) {
        val objects get() = File(dir, "objects")
    }

    /** A fresh, empty staging directory with an `objects` folder. */
    fun newDir(): File = File(root, PREFIX + UUID.randomUUID()).apply { File(this, "objects").mkdirs() }

    fun mark(dir: File, snapshotId: String) {
        if (!BackupFormat.isSnapshotId(snapshotId)) throw BackupException.Corrupt("snapshot_id")
        File(dir, MARKER).writeText(snapshotId)
    }

    /** The snapshot a staging directory holds; null when unmarked or malformed. Legacy dirs were named by the id. */
    fun snapshotOf(dir: File): String? {
        val marked = runCatching { File(dir, MARKER).takeIf(File::isFile)?.readText()?.trim() }.getOrNull()
        return marked?.takeIf(BackupFormat::isSnapshotId) ?: dir.name.takeIf(BackupFormat::isSnapshotId)
    }

    /**
     * Verifies and extracts one archive. [open] is called once per pass (the snapshot manifest is the last entry, so
     * the referenced set is only known after a full read). Wanted audio is moved to [audioDest] only after everything
     * checked out.
     */
    /** File-based staging (`open` lambda): used by the Drive restore overload and testable on the JVM. */
    fun stageFile(open: () -> InputStream, password: CharArray?, wantAudio: Boolean, audioDest: File): Extracted =
        stageArchive(
            {
                val raw = open()
                try { BackupArchive.openPlain(raw) { password } } catch (e: Throwable) { raw.close(); throw e }
            },
            wantAudio, audioDest,
        )

    fun stageArchive(open: () -> InputStream, wantAudio: Boolean, audioDest: File): Extracted {
        val first = open().use { BackupArchive.read(it) }
        val m = first.manifest
        val objects = m.objectHashes() + first.manifestSha
        val audio = if (wantAudio) m.audioHashes() else emptySet()
        val need = objects.sumOf { first.objectSizes[it] ?: 0L } + audio.sumOf { first.audioSizes[it] ?: 0L }
        if (freeSpace() - need < reserveBytes) throw BackupException.NoSpace()
        val dir = newDir()
        try {
            val audioTmp = File(dir, "audio")
            val limits = BackupArchive.ExtractLimits(objects, need, reserveBytes, freeSpace, checkEvery)
            val second = open().use { s -> BackupArchive.read(s, File(dir, "objects"), audioTmp, limits) { sha -> sha in audio } }
            // The same file both times (a provider could serve other bytes the second time).
            if (second.manifestSha != first.manifestSha) throw BackupException.Corrupt("changed")
            if (objects.any { !File(dir, "objects/$it").isFile } || audio.any { !File(audioTmp, it).isFile }) throw BackupException.Corrupt("missing_object")
            mark(dir, m.snapshotId)
            audioDest.mkdirs()
            for (sha in audio) {
                val src = File(audioTmp, sha)
                val dest = File(audioDest, sha)
                if (!src.renameTo(dest)) { src.copyTo(dest, overwrite = true); src.delete() }
            }
            audioTmp.deleteRecursively()
            return Extracted(dir, m, audio)
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }
}
