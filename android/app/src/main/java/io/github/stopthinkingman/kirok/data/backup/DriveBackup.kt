package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import io.github.stopthinkingman.kirok.network.gdrive.UploadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Settings snapshot the engine works from (GDRIVE_BACKUP_PLAN §4.1–4.2). */
data class DriveConfig(
    val device: DeviceInfo,
    val restoreInProgress: Boolean = false,
    val connected: Boolean = true,
    /** Automatic backup is on. A run by hand goes without it. */
    val autoOn: Boolean = true,
    val backupKeyStored: Boolean = false,
    val backupKey: String = "",
    val plainOk: Boolean = false,
    val includeVoice: Boolean = false,
    val includeAudio: Boolean = false,
    val lastSeq: Long = -1L,
    val lastFp: String = "",
    val lastOkMs: Long = 0L,
    val folderId: String? = null,
    val wifiOnly: Boolean = false,
    val cellularLimitBytes: Long = UploadPolicy.DEFAULT_CELLULAR_LIMIT_BYTES,
)

/** How the engine reports progress back to settings (tests keep it in memory). */
interface DriveUpdates {
    suspend fun onTry(nowMs: Long) {}
    suspend fun onFolderId(id: String) {}
    suspend fun onSeqOnly(seq: Long) {}
    suspend fun onUploaded(seq: Long, fingerprint: String, nowMs: Long) {}
    suspend fun onNeedsReconnect(value: Boolean) {}

    object Noop : DriveUpdates
}

/**
 * Google Drive backup engine (GDRIVE_BACKUP_PLAN §4.2). Pure JVM: a [DriveStore] (the real one is `DriveClient`) and
 * an archive writer (the real one wraps `BackupRunner.writeArchive`) are injected, so the whole flow runs against a
 * real SQLite database and a fake Drive.
 *
 * Text first (one archive per run, newest 5 per device kept), then original audio one file at a time keyed by
 * `(sha256, keyId)`. A resumable session URI lives in `state.json` right after the session starts; the pending file is
 * never re-encrypted for a retry. Never writes a plaintext archive when a stored key cannot be read.
 */
class DriveBackup(
    private val store: DriveStore,
    private val archive: suspend (File, BackupCrypto.Keyed?) -> ArchiveResult,
    private val audio: PcBackup.AudioPort?,
    private val seq: () -> Long,
    private val stateFile: File,
    private val workDir: File,
    private val config: suspend () -> DriveConfig,
    private val updates: DriveUpdates = DriveUpdates.Noop,
    private val clock: () -> Long = System::currentTimeMillis,
    private val route: () -> NetworkRoute = { NetworkRoute.WIFI },
    private val freeSpace: () -> Long = { workDir.let { if (it.exists()) it.usableSpace else it.absoluteFile.parentFile?.usableSpace ?: Long.MAX_VALUE } },
    private val audioRows: () -> List<AudioCandidate> = { emptyList() },
    private val onAudioStage: suspend () -> Unit = {},
    /** Held for a whole run and by [tidy] and [forget]: one for everything that uses the same [workDir]. */
    private val lock: Mutex = Mutex(),
) {
    data class Options(
        val manual: Boolean = false,
        val confirmed: Boolean = false,
        val deadlineMs: Long = Long.MAX_VALUE,
    )

    sealed class Outcome {
        data class Done(
            val recordings: Int,
            val archiveUploaded: Boolean,
            val audioUploaded: Int,
            val audioPending: Int,
            /** The run stopped at its time limit: continue soon. False = the rest waits for the network. */
            val timedOut: Boolean = false,
        ) : Outcome()
        object Held : Outcome()
        object EmptyGuard : Outcome()
        object NeedsReconnect : Outcome()
        object NeedsPassword : Outcome()
        object QuotaFull : Outcome()
        object Inactive : Outcome()
        data class Unavailable(val reason: String) : Outcome()
        object Restoring : Outcome()
        object Busy : Outcome()
    }

    private sealed class Up {
        data class Done(val fileId: String) : Up()
        data class Incomplete(val offset: Long) : Up()
        object Missing : Up()
        /** The password was set or changed meanwhile: nothing of this archive stays. */
        object OtherKey : Up()
    }

    private sealed class AudioUp {
        object Done : AudioUp()
        object Incomplete : AudioUp()
        /** Not wanted any more: see [wanted]. */
        object Dropped : AudioUp()
    }

    private var rootId: String? = null
    private var audioFolderId: String? = null

    suspend fun run(options: Options = Options()): Outcome = lock.withLock {
        try {
            runCaught(options)
        } finally {
            // Whatever was turned off or deleted meanwhile; also after an error or a stop.
            withContext(NonCancellable) { runCatching { dropUnwantedAudio(config()) } }
        }
    }

    /** After a change of the settings, a deletion, and when the app starts. A run that is on its way stops by itself first. */
    suspend fun tidy() = lock.withLock { dropUnwantedAudio(config()) }

    /** Disconnected: nothing of it stays. The run that is on its way would write its files again, so its end is waited for. */
    suspend fun forget() = lock.withLock { workDir.deleteRecursively() }

    /** What waits to be sent goes first, or it would be on Drive again after the next run. Returns how many could not be deleted. */
    suspend fun deleteBackups(ids: suspend () -> List<String>): Int {
        forget()
        return deleteEach(ids()) { store.delete(it) }
    }

    private fun audioOn(cfg: DriveConfig, byHand: Boolean): Boolean =
        audio != null && cfg.connected && cfg.includeAudio && (cfg.autoOn || byHand)

    /** [unreadable]: when the stored key cannot be read now, which says nothing about the copy. */
    private fun keyIdOf(cfg: DriveConfig, unreadable: String): String =
        try { BackupCrypto.keyId(BackupEncryption.folderKey(cfg.backupKeyStored, cfg.backupKey)) } catch (_: BackupException.KeyLost) { unreadable }

    private fun candidates(state: DriveBackupState): List<AudioCandidate> = audioRows()
        .filter { BackupFormat.isHash(it.sha256) && !RestoredAudio.isPlaceholder(it.mediaUri) && it.sha256 !in state.skip }
        .distinctBy { it.sha256 }

    /** Whether the copy [p] is still to be sent. */
    private fun wanted(p: DriveBackupState.PendingAudio, state: DriveBackupState, cfg: DriveConfig): Boolean =
        audioOn(cfg, p.byHand) && keyIdOf(cfg, p.keyId) == p.keyId && candidates(state).any { it.sha256 == p.sha }

    /**
     * The one place that removes a copy of a recording nobody will send. A copy without its entry in the state is a leftover
     * too, so one that could not be deleted is tried again the next time. While a restore writes the recordings, none is judged.
     */
    private fun dropUnwantedAudio(cfg: DriveConfig) {
        if (cfg.restoreInProgress) return
        val part = File(workDir, AUDIO_PART)
        val state = DriveBackupState.load(stateFile)
        val p = state.audioPending
        if (p != null && part.isFile && part.length() == p.size && wanted(p, state, cfg)) {
            if (cfg.autoOn && p.byHand) DriveBackupState.save(stateFile, state.copy(audioPending = p.copy(byHand = false)))
            return
        }
        try {
            if (p != null) DriveBackupState.save(stateFile, state.copy(audioPending = null))
        } finally {
            part.delete()
        }
    }

    private suspend fun runCaught(options: Options): Outcome = try {
        runInner(options)
    } catch (e: DriveException.QuotaFull) {
        Outcome.QuotaFull
    } catch (e: DriveException.NeedsReconnect) {
        updates.onNeedsReconnect(true)
        Outcome.NeedsReconnect
    } catch (e: DriveException.Unavailable) {
        Outcome.Unavailable(e.reason)
    } catch (e: WifiOnlyHoldException) {
        // Refused right before a request: the pending file and its session stay for the next run.
        Outcome.Held
    } catch (e: DriveException.Offline) {
        // The connection broke because Wi-Fi went away: the same wait, not a failure.
        if (UploadPolicy.routeAllowedNow({ config().wifiOnly }, route)) throw e
        Outcome.Held
    } catch (e: BackupException.KeyLost) {
        throw e
    }

    private suspend fun runInner(options: Options): Outcome {
        while (true) runOnce(options)?.let { return it }
    }

    /** Null: the key changed while the archive was sent, so it is made again. */
    private suspend fun runOnce(options: Options): Outcome? {
        rootId = null
        audioFolderId = null
        val cfg0 = config()
        if (cfg0.restoreInProgress) return Outcome.Restoring
        when (val token = store.tokenState()) {
            is TokenResult.Ok -> Unit
            is TokenResult.NeedsUser -> { updates.onNeedsReconnect(true); return Outcome.NeedsReconnect }
            is TokenResult.Unavailable -> return Outcome.Unavailable(token.reason)
        }
        updates.onTry(clock())
        val key = BackupEncryption.folderKey(cfg0.backupKeyStored, cfg0.backupKey)
        if (key == null && !cfg0.plainOk) return Outcome.NeedsPassword
        val keyId = BackupCrypto.keyId(key)

        var state = DriveBackupState.load(stateFile)
        if (state.pending != null && !state.pending.matches(key != null, keyId)) {
            // Written with another key setting (plain before a password was set, an old key, or by an older build
            // that did not record it): never upload or resume it. The local file and its session are dropped and the
            // archive is written again with the current key below.
            File(workDir, state.pending.file).delete()
            state = state.copy(pending = null)
            DriveBackupState.save(stateFile, state)
        }
        if (state.pending != null && !File(workDir, state.pending.file).isFile) {
            state = state.copy(pending = null)
            DriveBackupState.save(stateFile, state)
        }
        var pending = state.pending
        var archiveUploaded = false
        var uploadedMs = 0L
        var recordings = 0

        if (pending != null) {
            recordings = pending.recordings
            if (UploadPolicy.decide(pending.size, route(), cfg0.cellularLimitBytes, cfg0.wifiOnly) !is UploadDecision.Allowed) {
                return Outcome.Held
            }
            when (val up = uploadArchive(pending, key, options.deadlineMs)) {
                is Up.Done -> { archiveUploaded = true; uploadedMs = pending.createdMs; pending = null }
                Up.OtherKey -> return null
                is Up.Incomplete -> return if (config().restoreInProgress) Outcome.Restoring else Outcome.Done(recordings, false, 0, 0)
                Up.Missing -> {
                    state = DriveBackupState.load(stateFile).copy(pending = null)
                    DriveBackupState.save(stateFile, state)
                    pending = null
                }
            }
        }

        if (!archiveUploaded && pending == null) {
            val seqNow = seq()
            val needArchive = options.manual || seqNow != cfg0.lastSeq
            if (needArchive) {
                val cfg = config()
                if (cfg.restoreInProgress) return Outcome.Restoring
                workDir.mkdirs()
                if (freeSpace() < MIN_FREE_BYTES) throw BackupException.NoSpace()
                val file = File(workDir, pendingFileName(key != null))
                file.delete()
                val now = clock()
                val res = try {
                    archive(file, key)
                } catch (e: BackupException.Busy) {
                    file.delete()
                    return Outcome.Busy
                }
                recordings = res.recordings
                // Same content as the last upload is skipped only while that archive is still on Drive: untrashed,
                // inside the live root (verified by files.get this run) and tagged with this fingerprint. A trashed
                // or deleted root / archive is uploaded again from the file just written.
                val archives = if (res.fingerprint == cfg.lastFp) store.list(ARCHIVE_Q, SPACE) else null
                // Held while a missing root would be created: there is no live archive either, so it becomes pending below.
                val root = try { if (archives != null) resolveRoot(cfg) else null } catch (_: WifiOnlyHoldException) { null }
                if (archives != null && root != null && hasLiveArchive(archives, root, cfg.device.id, res.fingerprint)) {
                    file.delete()
                    updates.onSeqOnly(seqNow)
                } else {
                    val archives = archives ?: store.list(ARCHIVE_Q, SPACE)
                    if (res.recordings == 0 && archives.isNotEmpty() && !(options.manual && options.confirmed)) {
                        file.delete()
                        return Outcome.EmptyGuard
                    }
                    val p = DriveBackupState.PendingArchive(
                        file = file.name,
                        name = BackupRunner.fileName(now, key != null),
                        size = file.length(),
                        seq = seqNow,
                        fingerprint = res.fingerprint,
                        sessionUri = null,
                        createdMs = now,
                        recordings = res.recordings,
                        encrypted = key != null,
                        keyId = keyId,
                    )
                    state = DriveBackupState.load(stateFile).copy(pending = p)
                    DriveBackupState.save(stateFile, state)
                    if (UploadPolicy.decide(p.size, route(), cfg.cellularLimitBytes, cfg.wifiOnly) !is UploadDecision.Allowed) {
                        return Outcome.Held
                    }
                    when (val up = uploadArchive(p, key, options.deadlineMs)) {
                        is Up.Done -> { archiveUploaded = true; uploadedMs = p.createdMs }
                        Up.OtherKey -> return null
                        is Up.Incomplete -> return if (config().restoreInProgress) Outcome.Restoring else Outcome.Done(recordings, false, 0, 0)
                        Up.Missing -> {
                            state = DriveBackupState.load(stateFile).copy(pending = null)
                            DriveBackupState.save(stateFile, state)
                        }
                    }
                }
            }
        }

        if (archiveUploaded) cleanupRetention(cfg0.device.id, uploadedMs)

        var audioUploaded = 0
        var audioPending = 0
        val cfg = config()
        dropUnwantedAudio(cfg)
        if (audioOn(cfg, options.manual)) {
            state = DriveBackupState.load(stateFile)
            val part = File(workDir, AUDIO_PART)
            val rows = candidates(state)
            // Files not finished yet, for a hold in the middle of the stage.
            var left = rows.size
            if (rows.isNotEmpty()) try {
                // "Already uploaded" = a live (trashed = false) audio file inside the audio folder of the live root
                // verified above. Descendants of a trashed folder can still match `trashed = false` (G-3), so the
                // parent chain is checked too.
                val root = resolveRoot(cfg)
                val currentAudioFolder = liveAudioFolder(store.list(AUDIO_ROOT_Q, SPACE), root)?.also { audioFolderId = it }
                val have = uploadedAudio(store.list(AUDIO_Q, SPACE), currentAudioFolder)
                // All of it arrived, but the process ended or the last answer was lost before that was noted: nothing is left
                // to send. A copy that cannot be deleted is a leftover then, tried again by [dropUnwantedAudio].
                state.audioPending?.takeIf { (it.sha to it.keyId) in have }?.let {
                    state = state.copy(audioPending = null)
                    try { DriveBackupState.save(stateFile, state) } finally { part.delete() }
                }
                // A half-sent file first: preparing any other file would throw its part and session away.
                val started = state.audioPending?.sha
                val todo = rows.filter { (it.sha256 to keyId) !in have }.sortedByDescending { it.sha256 == started }
                left = todo.size
                if (todo.isNotEmpty()) {
                    onAudioStage()
                    for ((i, a) in todo.withIndex()) {
                        left = todo.size - i
                        if (clock() > options.deadlineMs) { audioPending += todo.size - i; break }
                        if (!UploadPolicy.unmeteredAllowed(route(), cfg.wifiOnly)) { audioPending += todo.size - i; break }
                        val now = config()
                        if (now.restoreInProgress) return Outcome.Restoring
                        if (!audioOn(now, options.manual)) break
                        // The rest goes with the new key, in another run.
                        if (keyIdOf(now, keyId) != keyId) { audioPending += todo.size - i; break }
                        workDir.mkdirs()
                        var ap = state.audioPending?.takeIf {
                            it.sha == a.sha256 && it.keyId == keyId && it.size == part.length() && part.isFile
                        }
                        if (ap == null) {
                            // Too large for the free space now: smaller files may still fit; tried again next run.
                            if (freeSpace() < a.sizeBytes + AUDIO_FREE_MARGIN) continue
                            if (state.audioPending != null) {
                                state = state.copy(audioPending = null)
                                DriveBackupState.save(stateFile, state)
                            }
                            part.delete()
                            val written = try {
                                writeAudioPart(a, key, part)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (written == null) {
                                // Only local files are touched here, so this is never the network: the original is
                                // unreadable now (deleted, permission lost). It must not hold up the files behind it and
                                // is not remembered, so a later run that can read it uploads it.
                                part.delete()
                                continue
                            }
                            if (written.sha != a.sha256) {
                                part.delete()
                                state = state.copy(skip = state.skip + (a.sha256 to "mismatch"))
                                DriveBackupState.save(stateFile, state)
                                continue
                            }
                            // Saved before its session exists (uploadAudio starts it): a hold in between keeps the file.
                            ap = DriveBackupState.PendingAudio(a.sha256, keyId, part.length(), null, written.plainSize, null, byHand = !now.autoOn)
                            state = state.copy(audioPending = ap)
                            DriveBackupState.save(stateFile, state)
                        }
                        when (uploadAudio(ap, part, key, cfg, options.deadlineMs)) {
                            AudioUp.Done -> {
                                part.delete()
                                state = state.copy(audioPending = null)
                                DriveBackupState.save(stateFile, state)
                                audioUploaded++
                            }
                            AudioUp.Dropped -> {
                                dropUnwantedAudio(config())
                                state = DriveBackupState.load(stateFile)
                            }
                            AudioUp.Incomplete -> {
                                audioPending += todo.size - i
                                if (config().restoreInProgress) return Outcome.Restoring
                                break
                            }
                        }
                    }
                }
            } catch (_: WifiOnlyHoldException) {
                // Like the check per file: what was uploaded counts, the rest waits for Wi-Fi.
                audioPending += left
            }
        }
        return Outcome.Done(recordings, archiveUploaded, audioUploaded, audioPending, timedOut = audioPending > 0 && clock() > options.deadlineMs)
    }

    private suspend fun uploadArchive(p: DriveBackupState.PendingArchive, key: BackupCrypto.Keyed?, deadlineMs: Long): Up {
        val file = File(workDir, p.file)
        if (!file.isFile) return Up.Missing
        var cfg = config()
        var session = p.sessionUri
        var offset = 0L
        // §3.2: a resumed session must still point at the live root (verified by files.get this run); a session
        // started in a folder that was trashed / replaced since (or saved without its folder) is started over.
        if (session != null && p.parent != resolveRoot(cfg)) {
            session = null
            setPendingSession(p, null, null)
        }
        if (session != null) {
            when (val st = store.uploadStatus(session, p.size)) {
                is UploadStatus.Resume -> offset = st.offset
                is UploadStatus.Complete -> { finishArchive(p, file); return Up.Done(st.fileId.orEmpty()) }
                UploadStatus.Expired -> { session = null; setPendingSession(p, null, null) }
            }
        }
        var forcedRelookup = false
        while (true) {
            if (session == null) {
                var root = resolveRoot(cfg)
                val meta = UploadMeta(
                    name = p.name,
                    parents = listOf(root),
                    appProperties = archiveProps(p, cfg),
                )
                val s = try {
                    store.startUpload(meta, p.size)
                } catch (e: DriveException.Api) {
                    if (e.httpCode == 404 && !forcedRelookup) {
                        forcedRelookup = true
                        root = resolveRoot(cfg, force = true)
                        store.startUpload(meta.copy(parents = listOf(root)), p.size)
                    } else throw e
                }
                session = s
                setPendingSession(p, session, root)
                offset = 0L
            }
            val cur = session!!
            val out = try {
                store.uploadFrom(cur, file, offset, deadlineMs) { config().let { it.connected && !it.restoreInProgress && sameKey(p, it) } }
            } catch (e: DriveException.Expired) {
                UploadOutcome.Expired
            }
            val current = config()
            if (!sameKey(p, current)) {
                // It may have arrived all the same.
                if (out is UploadOutcome.Done) store.delete(out.fileId)
                file.delete()
                DriveBackupState.save(stateFile, DriveBackupState.load(stateFile).copy(pending = null))
                return Up.OtherKey
            }
            when (out) {
                is UploadOutcome.Done -> { finishArchive(p, file); return Up.Done(out.fileId) }
                is UploadOutcome.Incomplete -> return Up.Incomplete(out.offset)
                UploadOutcome.Expired -> {
                    session = null
                    setPendingSession(p, null, null)
                    offset = 0L
                    cfg = current
                }
            }
        }
    }

    private fun sameKey(p: DriveBackupState.PendingArchive, cfg: DriveConfig): Boolean = keyIdOf(cfg, p.keyId.orEmpty()) == p.keyId

    private fun setPendingSession(p: DriveBackupState.PendingArchive, session: String?, parent: String?) {
        val state = DriveBackupState.load(stateFile)
        DriveBackupState.save(stateFile, state.copy(pending = p.copy(sessionUri = session, parent = parent)))
    }

    private suspend fun finishArchive(p: DriveBackupState.PendingArchive, file: File) {
        file.delete()
        val state = DriveBackupState.load(stateFile)
        DriveBackupState.save(stateFile, state.copy(pending = null))
        updates.onUploaded(p.seq, p.fingerprint, clock())
    }

    private suspend fun uploadAudio(
        initial: DriveBackupState.PendingAudio, part: File, key: BackupCrypto.Keyed?, cfg: DriveConfig, deadlineMs: Long,
    ): AudioUp {
        var ap = initial
        var state = DriveBackupState.load(stateFile)
        var done = false
        suspend fun goesOn() = config().let { !it.restoreInProgress && wanted(ap, state, it) }
        while (true) {
            if (!goesOn()) return stopped(ap, state)
            var session = ap.sessionUri
            var offset = 0L
            if (session != null && ap.parent != ensureAudioFolder(cfg)) {
                // The session's folder is no longer the live audio folder (trashed root, replaced): start over.
                session = null
                ap = ap.copy(sessionUri = null, parent = null)
                state = state.copy(audioPending = ap)
                DriveBackupState.save(stateFile, state)
            }
            if (session != null) {
                when (val st = store.uploadStatus(session, ap.size)) {
                    is UploadStatus.Resume -> offset = st.offset
                    is UploadStatus.Complete -> { done = true }
                    UploadStatus.Expired -> {
                        ap = ap.copy(sessionUri = null)
                        state = state.copy(audioPending = ap)
                        DriveBackupState.save(stateFile, state)
                    }
                }
            }
            if (done) break
            if (ap.sessionUri == null) {
                val folder = ensureAudioFolder(cfg)
                val meta = audioMeta(ap.sha, ap.keyId, ap.keyId != PLAIN, folder, ap.plainSize)
                val s = store.startUpload(meta, ap.size)
                ap = ap.copy(sessionUri = s, parent = folder)
                state = state.copy(audioPending = ap)
                DriveBackupState.save(stateFile, state)
                offset = 0L
            }
            val cur = ap.sessionUri!!
            val out = try {
                store.uploadFrom(cur, part, offset, deadlineMs) { goesOn() }
            } catch (e: DriveException.Expired) {
                UploadOutcome.Expired
            }
            when (out) {
                is UploadOutcome.Done -> { done = true }
                is UploadOutcome.Incomplete -> return stopped(ap, state)
                UploadOutcome.Expired -> {
                    ap = ap.copy(sessionUri = null)
                    state = state.copy(audioPending = ap)
                    DriveBackupState.save(stateFile, state)
                    continue
                }
            }
            break
        }
        return AudioUp.Done
    }

    /** The time limit or a restore: it goes on later. Otherwise it is not wanted any more. */
    private suspend fun stopped(ap: DriveBackupState.PendingAudio, state: DriveBackupState): AudioUp =
        config().let { if (it.restoreInProgress || wanted(ap, state, it)) AudioUp.Incomplete else AudioUp.Dropped }

    private data class Written(val sha: String, val plainSize: Long)

    private fun writeAudioPart(a: AudioCandidate, key: BackupCrypto.Keyed?, part: File): Written? {
        val input = audio?.open(a.mediaUri) ?: return null
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        input.use { ins ->
            FileOutputStream(part).use { raw ->
                val out = if (key != null) BackupCrypto.encrypt(raw, key) else raw
                try {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = ins.read(buf)
                        if (r < 0) break
                        md.update(buf, 0, r)
                        n += r
                        out.write(buf, 0, r)
                    }
                } finally {
                    if (out !== raw) out.close() else out.flush()
                }
            }
        }
        return Written(with(BackupFormat) { md.digest().hex() }, n)
    }

    /**
     * The live "Kirok 백업" folder for this run (§3.2). The cached `gdrive_folder_id` is verified once per run with
     * `files.get`: a trashed or missing (404) folder is dropped, then a live root is looked up by `ROOT_Q`
     * (`trashed = false`) or a new one is created. [force] (after a 404 on upload start) skips the current id.
     */
    private suspend fun resolveRoot(cfg: DriveConfig, force: Boolean = false): String {
        if (!force) rootId?.let { return it }
        val stale = if (force) rootId else null
        val cached = cfg.folderId?.takeIf { it.isNotBlank() && it != stale }
        if (cached != null && isLiveFolder(cached)) {
            rootId = cached
            return cached
        }
        val chosen = findOrCreateRoot(store, setOfNotNull(stale, cached))
        rootId = chosen
        audioFolderId = null
        if (chosen != cfg.folderId) updates.onFolderId(chosen)
        return chosen
    }

    private suspend fun isLiveFolder(id: String): Boolean = isLive(store, id)

    private suspend fun ensureAudioFolder(cfg: DriveConfig): String {
        val root = resolveRoot(cfg)
        audioFolderId?.let { return it }
        val found = liveAudioFolder(store.list(AUDIO_ROOT_Q, SPACE), root)
        if (found != null) { audioFolderId = found; return found }
        val created = store.createFolder(AUDIO_FOLDER_NAME, root, mapOf(APP_KIND to KIND_AUDIO_ROOT))
        audioFolderId = created
        return created
    }

    /** [justMade]: that archive stays whatever the clock said when the others were made. */
    private suspend fun cleanupRetention(deviceId: String, justMade: Long) {
        val files = runCatching { store.list(ARCHIVE_Q, SPACE) }.getOrNull() ?: return
        val mine = files.filter { it.appProperties[APP_DEVICE] == deviceId }.sortedWith(
            compareByDescending<io.github.stopthinkingman.kirok.network.gdrive.DriveFile> {
                val made = it.appProperties[APP_CREATED_MS]?.toLongOrNull() ?: 0L
                if (made == justMade) Long.MAX_VALUE else made
            }.thenByDescending { it.name },
        )
        mine.drop(BackupRunner.KEEP_FOLDER_FILES).forEach { f -> runCatching { store.delete(f.id) } }
    }

    private fun archiveProps(p: DriveBackupState.PendingArchive, cfg: DriveConfig) = mapOf(
        APP_KIND to KIND_ARCHIVE,
        APP_DEVICE to cfg.device.id,
        APP_DEVICE_NAME to truncateUtf8(cfg.device.name, 60),
        APP_CREATED_MS to p.createdMs.toString(),
        APP_RECORDINGS to p.recordings.toString(),
        APP_FORMAT to BackupFormat.FORMAT.toString(),
        APP_ENCRYPTED to if (p.encrypted == true) "1" else "0",
        APP_FINGERPRINT to p.fingerprint,
    )

    private fun audioMeta(sha: String, keyId: String, encrypted: Boolean, folder: String, plainSize: Long) = UploadMeta(
        name = if (encrypted) "$sha.$keyId.enc" else sha,
        parents = listOf(folder),
        appProperties = mapOf(
            APP_KIND to KIND_AUDIO,
            APP_SHA to sha,
            APP_KEY_ID to keyId,
            APP_PLAIN_SIZE to plainSize.toString(),
        ),
    )

    companion object {
        private suspend fun isLive(store: DriveStore, id: String): Boolean = store.getFile(id)?.let { !it.trashed && it.id.isNotBlank() } == true

        private suspend fun findOrCreateRoot(store: DriveStore, dead: Set<String>): String =
            store.list(ROOT_Q, SPACE).firstOrNull { it.id.isNotBlank() && !it.trashed && it.id !in dead }?.id
                ?: store.createFolder(ROOT_NAME, null, mapOf(APP_KIND to KIND_ROOT))

        /** The live "Kirok 백업" folder for what is put next to the backups. */
        suspend fun liveRoot(store: DriveStore, cached: String?): String =
            cached?.takeIf { it.isNotBlank() && isLive(store, it) } ?: findOrCreateRoot(store, setOfNotNull(cached))

        /** Deletes every id; one failure does not stop the rest. Returns how many could not be deleted. */
        suspend fun deleteEach(ids: List<String>, delete: suspend (String) -> Unit): Int {
            var failed = 0
            for (id in ids) {
                try {
                    delete(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed++
                }
            }
            return failed
        }

        const val SPACE = "drive"
        const val PLAIN = "plain"
        const val ROOT_NAME = "Kirok 백업"
        const val AUDIO_FOLDER_NAME = "audio"
        const val PENDING_PLAIN = "pending.kirokbackup"
        const val AUDIO_PART = "audio.part"
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
        const val AUDIO_FREE_MARGIN = 200L * 1024 * 1024

        const val APP_KIND = "kirokKind"
        const val APP_DEVICE = "device"
        const val APP_DEVICE_NAME = "deviceName"
        const val APP_CREATED_MS = "createdMs"
        const val APP_RECORDINGS = "recordings"
        const val APP_FORMAT = "format"
        const val APP_ENCRYPTED = "encrypted"
        const val APP_FINGERPRINT = "fp"
        const val APP_SHA = "sha"
        const val APP_KEY_ID = "keyId"
        const val APP_PLAIN_SIZE = "plainSize"

        const val KIND_ROOT = "root"
        const val KIND_ARCHIVE = "archive"
        const val KIND_AUDIO_ROOT = "audio-root"
        const val KIND_AUDIO = "audio"

        const val ROOT_Q = "appProperties has { key='kirokKind' and value='root' } and trashed = false"
        const val ARCHIVE_Q = "appProperties has { key='kirokKind' and value='archive' } and trashed = false"
        const val AUDIO_ROOT_Q = "appProperties has { key='kirokKind' and value='audio-root' } and trashed = false"
        const val AUDIO_Q = "appProperties has { key='kirokKind' and value='audio' } and trashed = false"

        /**
         * True when [archives] holds this device's archive with [fingerprint], untrashed and directly inside the live
         * [root] (a file inside a trashed folder can still match `trashed = false`, G-3). Archives uploaded before the
         * fingerprint was recorded do not count, so they are uploaded once more.
         */
        fun hasLiveArchive(archives: List<DriveFile>, root: String, deviceId: String, fingerprint: String): Boolean =
            archives.any {
                !it.trashed && root in it.parents && it.appProperties[APP_DEVICE] == deviceId &&
                    it.appProperties[APP_FINGERPRINT] == fingerprint
            }

        /** The audio folder under the live [root]: not trashed, with [root] as a parent (G-3), or null. */
        fun liveAudioFolder(audioRoots: List<DriveFile>, root: String): String? =
            audioRoots.firstOrNull { it.id.isNotBlank() && !it.trashed && root in it.parents }?.id

        /**
         * `(sha, keyId)` pairs that count as already on Drive: only untrashed audio files whose parent is the live
         * [audioFolder]. A trashed file, or one inside a trashed / other folder, does not count (it is uploaded again).
         */
        fun uploadedAudio(remote: List<DriveFile>, audioFolder: String?): Set<Pair<String, String>> {
            if (audioFolder.isNullOrBlank()) return emptySet()
            return remote.mapNotNull { f ->
                if (f.trashed || audioFolder !in f.parents) return@mapNotNull null
                val sha = f.appProperties[APP_SHA]?.takeIf { BackupFormat.isHash(it) } ?: return@mapNotNull null
                sha to (f.appProperties[APP_KEY_ID] ?: PLAIN)
            }.toSet()
        }

        fun pendingFileName(encrypted: Boolean): String = PENDING_PLAIN + if (encrypted) ".enc" else ""

        /** §4.2-4: sha256 of sorted unit object hashes + sorted global hashes + encrypted flag + keyId (no time/nonce). */
        fun archiveFingerprint(unitShas: Collection<String>, globalShas: Collection<String>, encrypted: Boolean, keyId: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun add(s: String) { md.update(s.toByteArray(Charsets.UTF_8)); md.update('\n'.code.toByte()) }
            unitShas.sorted().forEach { add("u:$it") }
            globalShas.sorted().forEach { add("g:$it") }
            add("e:${if (encrypted) 1 else 0}")
            add("k:$keyId")
            return with(BackupFormat) { md.digest().hex() }
        }

        fun truncateUtf8(s: String, maxBytes: Int): String {
            val bytes = s.toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return s
            var end = maxBytes
            while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
            return String(bytes, 0, end, Charsets.UTF_8)
        }
    }
}
