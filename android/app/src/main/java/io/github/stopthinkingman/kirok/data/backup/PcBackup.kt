package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException

/**
 * One PC backup run (BACKUP_PLAN §6.1 ②–⑥), free of Android types so the whole flow runs on the JVM against a real
 * SQLite file and a MockWebServer bridge.
 *
 * Text first: units, globals and photos are committed in one snapshot before any audio is sent; audio then goes one
 * file at a time (gate asked per file, SHA checked on the phone first) and the same snapshot id is committed again with
 * the audio entries filled in.
 */
class PcBackup(
    private val sql: BackupSql,
    private val exporter: BackupExporter,
    private val staging: ObjectStaging,
    private val client: BackupClient,
    private val stateFile: File,
    private val audio: AudioPort?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> ByteArray = { ByteArray(4).also { java.security.SecureRandom().nextBytes(it) } },
) {
    /** Reads the phone's audio. [allowed] is asked right before each file (latest network + settings). */
    interface AudioPort {
        suspend fun allowed(sizeBytes: Long): Boolean
        /** The Wi-Fi-only switches alone, asked again right before each PUT (hashing and `429 busy` waits take time). */
        suspend fun routeAllowed(): Boolean = true
        fun open(uri: String): InputStream?
    }

    data class Options(
        val device: DeviceInfo,
        val settings: Map<String, JsonPrimitive>?,
        /** The last snapshot this device committed (empty-snapshot guard). */
        val lastSnapshot: String?,
        /** "지금 백업" after the user confirmed an empty / shrunk snapshot. */
        val confirmed: Boolean = false,
        val objectLimitBytes: Long = Long.MAX_VALUE,
        val audioLimitBytes: Long = Long.MAX_VALUE,
        val deadlineMs: Long = Long.MAX_VALUE,
        /** Re-serialize every unit (state.json missing or corrupt is handled the same way). */
        val full: Boolean = false,
    )

    sealed class Outcome {
        data class Done(
            val snapshotId: String,
            val recordings: Int,
            val audioUploaded: Int,
            /** Audio left for a later run (network gate, time limit). */
            val audioPending: Int,
            val skippedOversize: Int,
            /** The run stopped at its time limit: continue soon. */
            val timedOut: Boolean = false,
            /** Part of [audioPending] waits for the network. Neither = the PC refused (audio off, storage full). */
            val held: Boolean = false,
        ) : Outcome()
        /** Nothing committed: the device has no recordings while the PC holds a backup (§6.1 빈 스냅샷). */
        object EmptyGuard : Outcome()
        data class ShrinkConfirm(val previous: Int, val current: Int) : Outcome()
        /** Wi-Fi only on a metered network: nothing sent. */
        object Held : Outcome()
    }

    private fun key(id: Long) = id.toString()

    suspend fun run(o: Options): Outcome {
        val dirty = sql.query("SELECT recordingId, atMs FROM backup_dirty").associate { (it["recordingId"] as Number).toLong() to (it["atMs"] as Number).toLong() }
        val state = BackupState.load(stateFile)
        val ids = exporter.recordingIds()
        val units = LinkedHashMap<String, BackupState.UnitState>()
        var exported = 0
        // The photo setting changed (or is unknown): cached units would keep sending excluded photos (or miss new ones).
        val photosChanged = state.includePhotos != exporter.includePhotos
        for (id in ids) {
            val cached = state.units[key(id)]
            val fresh = o.full || photosChanged || cached == null || id in dirty ||
                (!exporter.includePhotos && cached.ref.photos.isNotEmpty()) ||
                !staging.file(cached.ref.objectSha).isFile || cached.ref.photos.any { !staging.file(it).isFile }
            val u = if (fresh) {
                val e = exporter.exportUnit(id) ?: throw BackupException.ExportFailed()
                exported++
                BackupState.UnitState(e.ref, e.audio)
            } else cached
            if (u != null) units[key(id)] = u
        }
        if (exporter.failed.isNotEmpty()) throw BackupException.ExportFailed()
        val globals = exporter.exportGlobals(o.settings)
        var oversize = 0
        val kept = units.filterValues { u ->
            val size = u.ref.bytes + u.ref.photos.sumOf { staging.file(it).length() }
            (size <= o.objectLimitBytes).also { if (!it) oversize++ }
        }
        val live = kept.values.count { !it.ref.tombstone }
        if (live == 0 && o.lastSnapshot != null && !o.confirmed) return Outcome.EmptyGuard

        val candidates = kept.values.mapNotNull { u -> u.audio?.takeIf { !u.ref.tombstone && it.sha256 !in state.audioMismatch && !RestoredAudio.isPlaceholder(it.mediaUri) } }
            .filter { audio != null }
        /** Real byte counts read while hashing (the DB's sizeBytes can be 0 or stale). */
        val sizes = HashMap<String, Long>()
        var snapshotId = BackupFormat.snapshotId(clock(), random())
        val onBridge = HashSet<String>()
        fun manifest() = BackupSnapshots.manifest(
            kept.values.map { u ->
                val a = u.audio?.takeIf { it.sha256 in onBridge && !u.ref.tombstone }
                u.ref.copy(audio = a?.let { AudioRef(it.sha256, sizes[it.sha256] ?: it.sizeBytes, it.mime) })
            },
            globals, o.device, clock(), ByteArray(4), snapshotId,
        )

        val missing = try {
            client.check(manifest().objectHashes(), candidates.map { it.sha256 })
        } catch (e: BridgeException.WifiOnlyHold) {
            return Outcome.Held
        }
        onBridge += candidates.map { it.sha256 }
        onBridge.removeAll(missing.audio.toSet())
        // Nothing changed since the last commit: no new snapshot (retention keeps real history, not copies). An audio
        // upload below then replaces that same snapshot.
        val unchanged = exported == 0 && !photosChanged && dirty.isEmpty() && missing.objects.isEmpty() && !o.full && !o.confirmed &&
            o.lastSnapshot?.let(BackupFormat.SNAPSHOT_ID::matches) == true
        if (unchanged) {
            snapshotId = o.lastSnapshot!!
        } else {
            try {
                missing.objects.forEach { upload(it) }
                when (val c = commit(o.device.id, snapshotId, ::manifest, onBridge, o.confirmed)) {
                    is BackupClient.Commit.SuspiciousShrink -> return Outcome.ShrinkConfirm(c.previous, c.current)
                    else -> Unit
                }
            } catch (e: BridgeException.WifiOnlyHold) {
                return Outcome.Held
            }
        }
        // ④ text is safe: clear exactly the marks that were read before serializing (later edits stay marked).
        for ((id, at) in dirty) sql.exec("DELETE FROM backup_dirty WHERE recordingId = ? AND atMs = ?", listOf(id, at))
        var newState = BackupState(kept, state.audioMismatch, if (o.full) clock() else state.lastFullMs, exporter.includePhotos)
        BackupState.save(stateFile, newState)
        pruneStaging(kept.values, globals)

        // ⑤ audio, one file at a time
        var uploaded = 0
        var pending = 0
        var held = false
        val port = audio
        if (port != null) {
            val todo = candidates.filter { it.sha256 !in onBridge }.distinctBy { it.sha256 }
            for ((i, a) in todo.withIndex()) {
                if (clock() > o.deadlineMs) { pending += todo.size - i; break }
                if (a.sizeBytes > o.audioLimitBytes) continue
                if (!port.allowed(a.sizeBytes)) { pending++; held = true; continue }
                val ok = try {
                    putAudio(port, a, o.audioLimitBytes, sizes)
                } catch (e: BridgeException.WifiOnlyHold) {
                    pending++; held = true; continue
                } catch (e: BridgeException.Api) {
                    if (e.code == "audio_disabled" || e.code == "backup_quota_exceeded") { pending += todo.size - i; break }
                    if (e.code == "body_too_large" || e.code == "hash_mismatch") false else throw e
                }
                when (ok) {
                    true -> { onBridge += a.sha256; uploaded++ }
                    false -> { newState = newState.copy(audioMismatch = newState.audioMismatch + a.sha256); BackupState.save(stateFile, newState) }
                    null -> Unit // unreadable now (moved, permission lost) or over the limit: try again next run
                }
            }
            // ⑥ same snapshot id again with the audio entries
            if (uploaded > 0) {
                try { commit(o.device.id, snapshotId, ::manifest, onBridge, true) } catch (e: BridgeException.WifiOnlyHold) { pending++; held = true }
            }
        }
        return Outcome.Done(snapshotId, live, uploaded, pending, oversize, timedOut = pending > 0 && clock() > o.deadlineMs, held = held)
    }

    /**
     * true = uploaded (or already there), false = the file is not that audio any more, null = unreadable / too large.
     * The file is hashed first and its real length counted: that length (never the DB's sizeBytes) is the PUT's
     * Content-Length.
     */
    private suspend fun putAudio(port: AudioPort, a: AudioCandidate, limit: Long, sizes: MutableMap<String, Long>): Boolean? {
        var length = 0L
        val actual = try {
            port.open(a.mediaUri)?.use { input ->
                val md = java.security.MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n); length += n }
                with(BackupFormat) { md.digest().hex() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // a local read only: never the network
        } ?: return null
        if (actual != a.sha256) return false
        if (length > limit) return null
        // The first answer was for the DB's size, which can be 0 or stale.
        if (length != a.sizeBytes && !port.allowed(length)) throw BridgeException.WifiOnlyHold()
        var source: SourceStream? = null
        try {
            client.putAudio(a.sha256, length, port::routeAllowed) { SourceStream(length) { port.open(a.mediaUri) }.also { source = it } }
        } catch (e: BridgeException.Offline) {
            // OkHttp reports a failed body like a failed connection; only the stream knows which one it was.
            if (source?.broken != true) throw e
            return null
        }
        sizes[a.sha256] = length
        return true
    }

    /** The original while it is sent. [broken]: it could not be read, or is no longer [length] bytes long. */
    private class SourceStream(private val length: Long, private val open: () -> InputStream?) : InputStream() {
        @Volatile var broken = false
            private set
        private var total = 0L
        private var input: InputStream? = null // opened on the first read, so that a failed open is seen here too

        private fun <T> local(block: () -> T?): T = try {
            block() ?: throw java.io.IOException("unreadable")
        } catch (e: Exception) {
            broken = true
            throw e as? java.io.IOException ?: java.io.IOException(e)
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = local { (input ?: open().also { input = it })?.read(b, off, len) }
            if (n > 0) total += n
            if (total > length || n < 0 && total < length) broken = true
            return n
        }

        override fun close() { input?.close() }
    }

    private suspend fun upload(sha: String) {
        val f = staging.file(sha)
        if (!f.isFile) throw BackupException.Corrupt("staging")
        client.putObject(sha, f)
    }

    /**
     * 409 missing_objects: upload the listed objects and commit again (at most twice). Audio the bridge no longer has is
     * dropped from this manifest (the audio step uploads it, then commits once more).
     */
    private suspend fun commit(
        device: String, id: String, build: () -> SnapshotManifest, onBridge: MutableSet<String>, confirmShrink: Boolean,
    ): BackupClient.Commit {
        var attempt = 0
        while (true) {
            val bytes = BackupFormat.json.encodeToString(SnapshotManifest.serializer(), build()).toByteArray()
            val r = client.commit(device, id, bytes, confirmShrink)
            if (r !is BackupClient.Commit.MissingBlobs) return r
            if (attempt++ >= 2) throw BackupException.Corrupt("missing_objects")
            r.missing.objects.forEach { upload(it) }
            onBridge.removeAll(r.missing.audio.toSet())
        }
    }

    /** Keeps only what the current state references (the staging directory never grows without bound). */
    private fun pruneStaging(units: Collection<BackupState.UnitState>, globals: BackupGlobals) {
        val keep = HashSet<String>()
        units.forEach { keep += it.ref.objectSha; keep += it.ref.photos }
        keep += globals.all()
        staging.dir.listFiles()?.forEach { f -> if (f.name !in keep) f.delete() }
    }
}
