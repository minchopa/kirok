package io.github.stopthinkingman.kirok.data.backup

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import io.github.stopthinkingman.kirok.AppGraph
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.data.budget.UploadDecision
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.imports.ImportRules
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.util.MediaUris
import io.github.stopthinkingman.kirok.util.NetworkGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID

/** Result of writing one archive: recording count and the content fingerprint used by the Drive change check (§4.2-4). */
data class ArchiveResult(val recordings: Int, val fingerprint: String)

/**
 * Android side of backup and restore (BACKUP_PLAN §5, §6): wires [PcBackup], [BackupArchive] and [RestoreEngine] to
 * Room, DataStore, the content resolver and the bridge. Backup and restore exclude each other through [LOCK].
 */
class BackupRunner(private val context: Context, private val graph: AppGraph) {
    private val files get() = context.filesDir
    private val sql: BackupSql by lazy { RoomBackupSql(graph.db) }
    private val staging get() = ObjectStaging(File(files, "backup/objects"))
    private val stateFile get() = File(files, "backup/state.json")
    private val attachments get() = File(files, "attachments")
    private val restoreRoot get() = File(files, "restore")
    val restoreAudioDir: File get() = File(restoreRoot, "audio").apply { mkdirs() }
    private val restoreStaging get() = RestoreStaging(restoreRoot)

    /** Foreground-service hook for the audio stage of a Drive backup (set by [DriveBackupWorker]). */
    @Volatile var onDriveAudioStage: (suspend () -> Unit)? = null

    companion object {
        /** Process-wide: one backup or restore at a time. */
        val LOCK = Mutex()
        /** The files of `filesDir/gdrive`: one Drive backup, or one cleanup, at a time. */
        private val DRIVE_FILES = Mutex()
        const val KEEP_FOLDER_FILES = 5
        /** Drive file ids are opaque URL-safe tokens; anything else never becomes a path (§3.7, R-5). */
        private val DRIVE_ID = Regex("^[A-Za-z0-9_-]{1,256}$")
        private val random = SecureRandom()

        fun newDeviceId(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        fun fileName(nowMs: Long, encrypted: Boolean): String {
            val t = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault())
            val stamp = "%04d%02d%02d-%02d%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
            return "Kirok-백업-$stamp.${BackupArchive.EXTENSION}" + if (encrypted) ".enc" else ""
        }
    }

    // ---- common

    private fun photoFile(rel: String): File? {
        val root = attachments.canonicalFile
        val f = File(root, rel).canonicalFile
        return f.takeIf { it.path.startsWith(root.path + File.separator) && it.isFile }
    }

    private fun exporter(s: AppSettings, stage: ObjectStaging, includeVoice: Boolean = s.voiceBackupPc) =
        BackupExporter(sql, stage, ::photoFile, BackupSettingsPolicy.secretsOf(s), s.backupPhotos, includeVoice)

    private suspend fun device(s: AppSettings): DeviceInfo {
        val id = graph.settings.ensureBackupDeviceId(::newDeviceId)
        return DeviceInfo(id, Build.MODEL.orEmpty().take(64), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    }

    fun client(s: AppSettings): BackupClient =
        BackupClient(graph.http, s.bridgeUrl, s.bridgeToken, sendAllowed = graph::bridgeSendAllowed)

    fun dirtyCount(): Int = (sql.long("SELECT COUNT(*) FROM backup_dirty") ?: 0L).toInt()

    // ---- PC backup (§6.1)

    sealed class Run {
        data class Finished(val outcome: PcBackup.Outcome) : Run()
        object Inactive : Run()
        object Restoring : Run()
        object Busy : Run()
    }

    private val audioPort = object : PcBackup.AudioPort {
        override suspend fun allowed(sizeBytes: Long): Boolean {
            val s = graph.settings.current()
            if (!s.backupAudio) return false
            return UploadPolicy.decide(sizeBytes, NetworkGate.route(context), s.cellularLimitBytes, s.wifiOnly || s.backupAudioWifiOnly) is UploadDecision.Allowed
        }

        override suspend fun routeAllowed(): Boolean = UploadPolicy.routeAllowedNow(
            wifiOnly = { graph.settings.current().let { it.wifiOnly || it.backupAudioWifiOnly } },
            route = { NetworkGate.route(context) },
        )

        override fun open(uri: String): InputStream? =
            if (RestoredAudio.isPlaceholder(uri)) null else runCatching { context.contentResolver.openInputStream(Uri.parse(uri)) }.getOrNull()
    }

    suspend fun backupPc(manual: Boolean, confirmed: Boolean = false, deadlineMs: Long = Long.MAX_VALUE): Run = withContext(Dispatchers.IO) {
        if (!LOCK.tryLock()) return@withContext Run.Busy
        try {
            val s = graph.settings.current()
            if (s.restoreInProgress) return@withContext Run.Restoring
            if (!s.pcBackupActive) return@withContext Run.Inactive
            graph.settings.markBackupTry(System.currentTimeMillis())
            val stage = staging
            val caps = s.bridgeCapabilities
            val pc = PcBackup(
                sql, exporter(s, stage), stage, client(s), stateFile,
                audio = audioPort.takeIf { s.backupAudio && caps.backupAudio },
            )
            val out = pc.run(
                PcBackup.Options(
                    device = device(s),
                    settings = graph.settings.exportRestorable(),
                    lastSnapshot = s.backupLastSnapshot,
                    confirmed = manual && confirmed,
                    objectLimitBytes = caps.backupObjectMb.takeIf { it > 0 }?.let { it * 1024L * 1024 } ?: Long.MAX_VALUE,
                    audioLimitBytes = caps.backupAudioMb.takeIf { it > 0 }?.let { it * 1024L * 1024 } ?: Long.MAX_VALUE,
                    deadlineMs = deadlineMs,
                ),
            )
            if (out is PcBackup.Outcome.Done) graph.settings.markBackupOk(out.snapshotId, System.currentTimeMillis())
            Run.Finished(out)
        } finally {
            LOCK.unlock()
        }
    }

    // ---- file / folder backup (§5)

    /** Bytes the audio of live recordings would add (shown before "원본 오디오 포함"). */
    fun audioBytes(): Long = sql.long("SELECT COALESCE(SUM(sizeBytes), 0) FROM recordings WHERE deletedAtMs IS NULL AND audioSha256 IS NOT NULL AND mediaUri NOT LIKE 'kirok-restored:%'") ?: 0

    /**
     * Writes one `.kirokbackup` to [out], encrypted with [key] when [encrypt]. Returns the number of recordings. A fresh
     * staging directory is used (never the PC state), deleted afterwards. [encrypt] without a key throws
     * [BackupException.KeyLost] before a single byte is written (never a silent plaintext fallback).
     */
    suspend fun writeArchive(
        out: OutputStream, encrypt: Boolean, key: BackupCrypto.Keyed?, includeAudio: Boolean, includeVoice: Boolean = false,
    ): ArchiveResult = withContext(Dispatchers.IO) {
        val target = BackupEncryption.sink(out, encrypt, key)
        LOCK.withLock {
            val s = graph.settings.current()
            if (s.restoreInProgress) throw BackupException.Busy()
            val stage = ObjectStaging(File(context.cacheDir, "backup-file-${UUID.randomUUID()}"))
            try {
                val (units, globals) = BackupSnapshots.exportAll(exporter(s, stage, includeVoice), graph.settings.exportRestorable())
                val entries = mutableListOf<BackupArchive.AudioEntry>()
                val refs = units.map { u ->
                    val a = u.audio?.takeIf { includeAudio && !u.ref.tombstone && !RestoredAudio.isPlaceholder(it.mediaUri) }
                    val ok = a != null && runCatching { audioPort.open(a.mediaUri)?.use { BackupFormat.sha256(it) } }.getOrNull() == a.sha256
                    if (ok && entries.none { it.sha == a!!.sha256 }) {
                        entries += BackupArchive.AudioEntry(a!!.sha256) { audioPort.open(a.mediaUri) ?: throw java.io.IOException("unreadable") }
                    }
                    if (ok) u.ref.copy(audio = AudioRef(a!!.sha256, a.sizeBytes, a.mime)) else u.ref
                }
                val m = BackupSnapshots.manifest(refs, globals, device(s), System.currentTimeMillis(), ByteArray(4).also(random::nextBytes))
                BackupArchive.write(target, m, { sha -> stage.file(sha).takeIf(File::isFile)?.inputStream() }, entries)
                if (encrypt) target.close() else target.flush()
                val fingerprint = DriveBackup.archiveFingerprint(
                    units.map { it.ref.objectSha }, globals.all(), encrypt, BackupCrypto.keyId(key),
                )
                ArchiveResult(m.counts.recordings, fingerprint)
            } finally {
                stage.dir.deleteRecursively()
            }
        }
    }

    /** "백업 폴더" one-tap: a new file in the granted tree, then only the newest [KEEP_FOLDER_FILES] are kept. */
    suspend fun backupToFolder(includeAudio: Boolean): Int = withContext(Dispatchers.IO) {
        val s = graph.settings.current()
        val tree = s.backupSafTree?.let(Uri::parse) ?: throw BackupException.FolderLost()
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
        if (!granted) throw BackupException.FolderLost()
        // Checked before the file is created: a stored key that cannot be read stops the backup (no plaintext file).
        val key = BackupEncryption.folderKey(s.backupKeyStored, s.backupKey)
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val name = fileName(System.currentTimeMillis(), key != null)
        val doc = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", "$name.part")
            ?: throw BackupException.FolderLost()
        val n = try {
            resolver.openOutputStream(doc, "w")!!.use { writeArchive(it, key != null, key, includeAudio, BackupSettingsPolicy.voiceInFile(null, key != null)).recordings }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, doc) }; throw e
        }
        // Providers without rename keep ".part": still valid (the manifest-last rule guards half-written files).
        runCatching { DocumentsContract.renameDocument(resolver, doc, name) }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val ours = runCatching {
            resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to (c.getString(1) ?: "")) }
            }
        }.getOrNull().orEmpty().filter { (_, n) -> n.startsWith("Kirok-백업-") && (n.endsWith(".kirokbackup") || n.endsWith(".kirokbackup.enc")) }
            .sortedByDescending { it.second }
        ours.drop(KEEP_FOLDER_FILES).forEach { (id, _) -> runCatching { DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id)) } }
        n
    }

    // ---- Google Drive backup (GDRIVE_BACKUP_PLAN §4.2)

    fun dirtySeq(): Long = sql.long("SELECT value FROM backup_meta WHERE `key` = ?", listOf(BackupTables.SEQ_KEY)) ?: 0L

    fun driveDirty(s: AppSettings): Boolean = dirtySeq() != s.gdriveLastSeq

    fun audioCandidates(): List<AudioCandidate> = sql.query(
        "SELECT audioSha256, mediaUri, sizeBytes, mimeType FROM recordings WHERE deletedAtMs IS NULL AND audioSha256 IS NOT NULL AND mediaUri NOT LIKE 'kirok-restored:%'",
    ).mapNotNull { r ->
        val sha = r["audioSha256"] as? String ?: return@mapNotNull null
        val uri = r["mediaUri"] as? String ?: return@mapNotNull null
        if (!BackupFormat.isHash(sha) || RestoredAudio.isPlaceholder(uri)) return@mapNotNull null
        AudioCandidate(sha, uri, (r["sizeBytes"] as? Number)?.toLong() ?: 0L, r["mimeType"] as? String ?: "audio/mp4")
    }

    private inner class SettingsDriveUpdates : DriveUpdates {
        override suspend fun onTry(nowMs: Long) { graph.settings.markGdriveTry(nowMs) }
        override suspend fun onFolderId(id: String) { graph.settings.setGdriveFolderId(id) }
        override suspend fun onSeqOnly(seq: Long) { graph.settings.markGdriveSeqOnly(seq) }
        override suspend fun onUploaded(seq: Long, fingerprint: String, nowMs: Long) { graph.settings.markGdriveOk(seq, fingerprint, nowMs) }
        override suspend fun onNeedsReconnect(value: Boolean) { graph.settings.setGdriveNeedsReconnect(value) }
    }

    /**
     * One Drive backup run (§4.2). The shared [LOCK] is held only inside [writeArchive]; uploads stay outside it so a
     * PC backup or restore is never blocked for long.
     */
    suspend fun backupDrive(manual: Boolean, confirmed: Boolean = false, deadlineMs: Long = Long.MAX_VALUE): DriveBackup.Outcome =
        withContext(Dispatchers.IO) {
            val s0 = graph.settings.current()
            if (s0.restoreInProgress) return@withContext DriveBackup.Outcome.Restoring
            if (!s0.gdriveConnected) return@withContext DriveBackup.Outcome.Inactive
            if (!manual && !s0.gdriveBackupActive) return@withContext DriveBackup.Outcome.Inactive
            driveEngine(device(s0)).run(DriveBackup.Options(manual, confirmed, deadlineMs))
        }

    /**
     * Removes the copy of a recording that waited for Google Drive once it will not be sent: automatic or audio backup turned
     * off, another password, the recording deleted. After a disconnect nothing of the backup stays.
     */
    suspend fun tidyDrive() = withContext(Dispatchers.IO) {
        if (!File(files, "gdrive").exists()) return@withContext
        val s = graph.settings.current()
        val engine = driveEngine(DeviceInfo(s.backupDeviceId, ""))
        if (s.gdriveAccount.isBlank()) engine.forget() else engine.tidy()
    }

    /** Disconnected: see [DriveBackup.forget]. */
    suspend fun forgetDrive() = withContext(Dispatchers.IO) {
        driveEngine(DeviceInfo(graph.settings.current().backupDeviceId, "")).forget()
    }

    /** See [DriveBackup.deleteBackups]. */
    suspend fun deleteDriveBackups(ids: suspend () -> List<String>): Int = withContext(Dispatchers.IO) {
        driveEngine(DeviceInfo(graph.settings.current().backupDeviceId, "")).deleteBackups(ids)
    }

    private fun driveEngine(dev: DeviceInfo): DriveBackup {
        val store = io.github.stopthinkingman.kirok.network.gdrive.DriveClient(graph.http, graph.driveAuth, gate = graph.sendGate)
        return DriveBackup(
            store = store,
            archive = { file, key ->
                file.outputStream().use { out ->
                    writeArchive(out, key != null, key, includeAudio = false, includeVoice = graph.settings.current().gdriveVoice)
                }
            },
            audio = audioPort,
            seq = { dirtySeq() },
            stateFile = File(files, "gdrive/state.json"),
            workDir = File(files, "gdrive"),
            config = {
                val s = graph.settings.current()
                DriveConfig(
                    device = dev,
                    restoreInProgress = s.restoreInProgress,
                    connected = s.gdriveConnected,
                    autoOn = s.gdriveEnabled,
                    backupKeyStored = s.backupKeyStored,
                    backupKey = s.backupKey,
                    plainOk = s.gdrivePlainOk,
                    includeVoice = s.gdriveVoice,
                    includeAudio = s.gdriveAudio,
                    lastSeq = s.gdriveLastSeq,
                    lastFp = s.gdriveLastFp,
                    lastOkMs = s.gdriveLastOkMs,
                    folderId = s.gdriveFolderId,
                    wifiOnly = s.wifiOnly,
                    cellularLimitBytes = s.cellularLimitBytes,
                )
            },
            updates = SettingsDriveUpdates(),
            clock = System::currentTimeMillis,
            route = { NetworkGate.route(context) },
            freeSpace = { File(files, "gdrive").let { d -> if (d.exists()) d.usableSpace else files.usableSpace } },
            audioRows = { audioCandidates() },
            onAudioStage = { onDriveAudioStage?.invoke() },
            lock = DRIVE_FILES,
        )
    }

    fun gdriveStateExists(): Boolean = File(files, "gdrive/state.json").isFile

    fun gdriveHasPendingWork(): Boolean {
        val st = DriveBackupState.load(File(files, "gdrive/state.json"))
        return st.pending != null || st.audioPending != null
    }

    // ---- restore (§6.4)

    /** A verified snapshot whose objects sit in an app-named `filesDir/restore/incoming-<uuid>/objects`. */
    data class Staged(
        val manifest: SnapshotManifest, val dir: File, val fromPc: String?, val audioInArchive: Set<String>,
        val fromDrive: Boolean = false,
        /** Downloaded Drive archive (deleted when the restore ends or the sheet closes). */
        val tempFile: File? = null,
        /** Key derived from the file header when a password opened the archive (§4.5-4). */
        val passwordKey: BackupCrypto.Keyed? = null,
        /** True when Drive has at least one `kirokKind='audio'` file for the preview checkbox (§4.5-3). */
        val driveAudio: Boolean = false,
    ) {
        val objects get() = File(dir, "objects")
        fun source() = ObjectSource { sha -> File(objects, sha).takeIf(File::isFile)?.inputStream() }
    }

    /** Downloads one PC snapshot and every object it references (hash-checked), nothing written to the DB. */
    suspend fun stageFromPc(deviceId: String, snapshotId: String? = null): Staged = withContext(Dispatchers.IO) {
        val s = graph.settings.current()
        val c = client(s)
        val (id, bytes) = (if (snapshotId == null) c.latest(deviceId) else c.snapshot(deviceId, snapshotId))
            ?: throw BackupException.NotABackup()
        val m = BackupFormat.parseManifest(bytes.decodeToString())
        if (m.snapshotId != id) throw BackupException.Corrupt("snapshot_id")
        val rs = restoreStaging
        val dir = rs.newDir()
        try {
            val objects = File(dir, "objects")
            for (sha in m.objectHashes()) c.getObject(sha, File(objects, sha))
            File(dir, "manifest.json").writeBytes(bytes)
            rs.mark(dir, m.snapshotId)
            Staged(m, dir, deviceId, emptySet())
        } catch (e: Exception) {
            dir.deleteRecursively(); throw e
        }
    }

    /** Opens a `.kirokbackup[.enc]` and extracts it into staging while verifying every entry (§5.3). */
    suspend fun stageFromFile(uri: Uri, password: CharArray?, wantAudio: Boolean): Staged = withContext(Dispatchers.IO) {
        val open = { context.contentResolver.openInputStream(uri) ?: throw BackupException.NotABackup() }
        stageFromOpen(open, password, wantAudio)
    }

    /**
     * Open-lambda overload (§4.5): Drive restore opens `filesDir/restore/gdrive-<id>.kirokbackup` directly (tested on
     * the JVM without a ContentResolver). [fromDrive] marks the Drive preview branch; [tempFile] is cleaned up when
     * the restore ends or the sheet closes.
     */
    suspend fun stageFromFile(
        open: () -> InputStream, password: CharArray?, wantAudio: Boolean,
        fromDrive: Boolean = false, tempFile: File? = null, driveAudio: Boolean = false,
    ): Staged = withContext(Dispatchers.IO) {
        stageFromOpen(open, password, wantAudio, fromDrive, tempFile, driveAudio)
    }

    private fun stageFromOpen(
        open: () -> InputStream, password: CharArray?, wantAudio: Boolean,
        fromDrive: Boolean = false, tempFile: File? = null, driveAudio: Boolean = false,
    ): Staged {
        val keyed = password?.let { pw -> runCatching { open().use { BackupCrypto.keyedFromHeader(it, pw) } }.getOrNull() }
        val x = restoreStaging.stageFile(open, password, wantAudio, restoreAudioDir)
        return Staged(x.manifest, x.dir, null, x.audio, fromDrive, tempFile, keyed, driveAudio)
    }

    fun isEncrypted(uri: Uri): Boolean =
        runCatching { context.contentResolver.openInputStream(uri)!!.use { BackupArchive.isEncrypted(it) } }.getOrDefault(false)

    fun isEncrypted(open: () -> InputStream): Boolean =
        runCatching { open().use { BackupArchive.isEncrypted(it) } }.getOrDefault(false)

    /** §4.5-2: downloads one Drive archive (Range resume via `.part`), renames it to `.kirokbackup`, returns the file. */
    suspend fun downloadDriveArchive(archive: DriveFile): File = withContext(Dispatchers.IO) {
        val s = graph.settings.current()
        if (!UploadPolicy.routeAllowed(NetworkGate.route(context), s.wifiOnly)) throw BackupException.WifiOnly()
        val id = archive.id.takeIf { DRIVE_ID.matches(it) } ?: throw BackupException.Corrupt("file_id")
        val dir = File(restoreRoot, "gdrive").apply { mkdirs() }
        val part = File(dir, "gdrive-$id.part")
        val dest = File(dir, "gdrive-$id.${BackupArchive.EXTENSION}")
        val have = if (part.isFile) part.length() else 0L
        DriveClient(graph.http, graph.driveAuth).download(id, part, have)
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
        dest
    }

    /** §4.5-3: whether Drive holds any original audio file (shows the preview checkbox). */
    suspend fun driveAudioAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching { DriveRestore.audioFiles(DriveClient(graph.http, graph.driveAuth)).isNotEmpty() }.getOrDefault(false)
    }

    /** §4.5-5: list `kirokKind='audio'` files once per worker pass. */
    suspend fun driveAudioFiles(): List<DriveFile> = withContext(Dispatchers.IO) {
        DriveRestore.audioFiles(DriveClient(graph.http, graph.driveAuth))
    }

    /** §4.5-5: downloads, decrypts and SHA-checks one audio file into `restore/audio/<sha>`. */
    suspend fun restoreDriveAudio(file: DriveFile, sha: String, key: BackupCrypto.Keyed?): Boolean = withContext(Dispatchers.IO) {
        DriveRestore.restoreAudio(DriveClient(graph.http, graph.driveAuth), file, sha, key, restoreAudioDir)
    }

    fun preview(st: Staged): RestoreEngine.Preview = RestoreEngine(sql, st.source(), attachments).preview(st.manifest)

    data class Applied(val result: RestoreEngine.Result, val photos: Int)

    /**
     * §6.4 ①–⑥. [continueSet]: adopt the PC set's device id (empty device restoring from the PC). Workers are paused
     * through `restore_in_progress` for the whole run.
     */
    suspend fun apply(st: Staged, options: RestoreEngine.Options, continueSet: Boolean): Applied = withContext(Dispatchers.IO + NonCancellable) {
        // NonCancellable: once started, a restore always reaches its finally (restore_in_progress back to false), even
        // when the screen that started it goes away.
        LOCK.withLock {
            graph.settings.setRestoreInProgress(true)
            graph.separation.pauseForRestore()
            io.github.stopthinkingman.kirok.worker.WorkScheduler.pauseForRestore(context)
            try {
                val need = st.objects.walk().filter { it.isFile }.sumOf { it.length() } * 2
                if (files.usableSpace < need) throw BackupException.NoSpace()
                val engine = RestoreEngine(sql, st.source(), attachments)
                val r = engine.apply(st.manifest, options)
                val photos = engine.finishPhotos()
                r.settings?.let { graph.settings.applyRestored(it, r.remap::autoRule) }
                // Recompute the derived searchExtra for every restored/merged recording. Leave the flag false if it
                // fails so the next app start retries without making the restore itself fail.
                graph.settings.setSearchExtraV1(false)
                runCatching { graph.searchIndexer.backfill() }.onSuccess { graph.settings.setSearchExtraV1(true) }
                if (continueSet && st.fromPc != null) graph.settings.adoptBackupDeviceId(st.fromPc)
                if (st.fromDrive) {
                    val inherited = DriveRestoreRules.inheritKey(graph.settings.current().backupKeyStored, st.passwordKey)
                    inherited?.let { graph.settings.setBackupKey(it.encode()) }
                }
                // The next PC backup re-serializes everything (ids may have moved).
                stateFile.delete()
                st.dir.deleteRecursively()
                st.tempFile?.delete()
                Applied(r, photos)
            } finally {
                graph.settings.setRestoreInProgress(false)
                graph.library.changed()
                val now = graph.settings.current()
                io.github.stopthinkingman.kirok.worker.WorkScheduler.resumeAfterRestore(context, now.consentGiven && now.onboardingDone)
                runCatching { graph.separation.repair() }
                // The backup may hold voice fingerprints although the user has turned them off.
                graph.voiceLearner.eraseLeftoversInBackground()
                graph.voiceLearner.learnPendingInBackground()
            }
        }
    }

    /**
     * App start (§6.4 중단 복구): a restore whose process died. The staging directory named like the committed snapshot
     * finishes its photos; any other staging is a rolled-back restore and is removed. Returns true when a restore was
     * interrupted before its commit (the UI says "복원이 중단되었습니다").
     */
    suspend fun recoverOnStart(): Boolean = withContext(Dispatchers.IO) {
        val s = graph.settings.current()
        val engine = RestoreEngine(sql, { null }, attachments)
        val committed = engine.committedSnapshot()
        var interrupted = false
        val rs = restoreStaging
        restoreRoot.listFiles()?.filter { it.isDirectory && it.name != "audio" }?.forEach { dir ->
            val staged = rs.snapshotOf(dir)
            if (committed != null && staged == committed) {
                RestoreEngine(sql, { sha -> File(dir, "objects/$sha").takeIf(File::isFile)?.inputStream() }, attachments).recover(staged)
            } else if (s.restoreInProgress) {
                interrupted = true
            }
            dir.deleteRecursively()
        }
        // Committed but its staging is gone: photos that cannot be moved are dropped from their notes, marks cleared.
        if (engine.committedSnapshot() != null) engine.finishPhotos()
        if (s.restoreInProgress) graph.settings.setRestoreInProgress(false)
        runCatching { pruneRestoreAudio() }
        interrupted && committed == null
    }

    // ---- audio relink (§6.5)

    data class Placeholder(val id: Long, val sha: String, val name: String, val size: Long, val mime: String)

    fun placeholders(): List<Placeholder> = sql.query(
        "SELECT id, audioSha256, displayName, sizeBytes, mimeType FROM recordings WHERE mediaUri LIKE 'kirok-restored:%' AND deletedAtMs IS NULL AND audioSha256 IS NOT NULL",
    ).mapNotNull { r ->
        val sha = r["audioSha256"] as? String ?: return@mapNotNull null
        if (!BackupFormat.isHash(sha)) return@mapNotNull null
        Placeholder((r["id"] as Number).toLong(), sha, r["displayName"] as? String ?: "", (r["sizeBytes"] as? Number)?.toLong() ?: 0, r["mimeType"] as? String ?: "audio/mp4")
    }

    /** Points a placeholder row at [uri] (already hash-verified by the caller). */
    fun repoint(id: Long, uri: String): Boolean {
        var changed = false
        sql.tx {
            sql.exec(RestoredAudio.REPOINT_SQL, listOf(uri, System.currentTimeMillis(), id))
            changed = sql.string("SELECT mediaUri FROM recordings WHERE id = ?", listOf(id)) == uri
        }
        return changed
    }

    /** ① device first: MediaStore rows with the same name and size whose bytes hash to the row's SHA. */
    fun relinkFromDevice(p: Placeholder): Boolean {
        val resolver = context.contentResolver
        val ext = android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cands = runCatching {
            resolver.query(
                ext, arrayOf(android.provider.MediaStore.MediaColumns._ID),
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${android.provider.MediaStore.MediaColumns.SIZE} = ?",
                arrayOf(p.name, p.size.toString()), null,
            )?.use { c -> buildList { while (c.moveToNext()) add(android.content.ContentUris.withAppendedId(ext, c.getLong(0)).toString()) } }
        }.getOrNull().orEmpty()
        for (c in cands) {
            val ok = RestoredAudio.relink(
                io.github.stopthinkingman.kirok.data.db.RecordingEntity(
                    id = p.id, mediaUri = RestoredAudio.placeholder(p.sha), displayName = p.name, mimeType = p.mime,
                    source = io.github.stopthinkingman.kirok.data.model.RecordingSource.IMPORTED,
                    sizeBytes = p.size, durationMs = 0, dateAddedSec = 0, audioSha256 = p.sha,
                    state = io.github.stopthinkingman.kirok.data.model.RecordingState.SKIPPED,
                ),
                MediaUris.canonical(c),
                hash = { u -> resolver.openInputStream(Uri.parse(u))?.use { BackupFormat.sha256(it) } },
                repoint = ::repoint,
            )
            if (ok) return true
        }
        return false
    }

    /** ② an audio file already in `restore/audio` (archive or finished download): verified, moved to imports, repointed. */
    fun relinkFromStaged(p: Placeholder): Boolean {
        val f = File(restoreAudioDir, p.sha).takeIf(File::isFile) ?: return false
        if (BackupFormat.sha256(f) != p.sha) { f.delete(); return false }
        val ext = ImportRules.extension(p.name, p.mime)
        val dest = File(File(files, ImportRules.DIR).apply { mkdirs() }, ImportRules.storedName(UUID.randomUUID().toString(), ext))
        if (!f.renameTo(dest)) { f.copyTo(dest, overwrite = true); f.delete() }
        val ok = repoint(p.id, Uri.fromFile(dest).toString())
        if (!ok) dest.delete()
        return ok
    }

    /** `restore/audio` keeps only audio some placeholder row still waits for (a dismissed preview leaves none). */
    fun pruneRestoreAudio() {
        val wanted = placeholders().map { it.sha }.toSet()
        restoreAudioDir.listFiles()?.forEach { f -> if (f.name.removeSuffix(".part") !in wanted) f.delete() }
    }

    fun hasReadAudioPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE
        return androidx.core.content.ContextCompat.checkSelfPermission(context, perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}
