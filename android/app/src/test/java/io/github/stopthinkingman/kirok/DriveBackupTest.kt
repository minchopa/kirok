package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.budget.NetworkRoute
import io.github.stopthinkingman.kirok.data.backup.ArchiveResult
import io.github.stopthinkingman.kirok.data.backup.AudioCandidate
import io.github.stopthinkingman.kirok.data.backup.BackupArchive
import io.github.stopthinkingman.kirok.data.backup.BackupCrypto
import io.github.stopthinkingman.kirok.data.backup.BackupEncryption
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupRunner
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.AudioFollowUp
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.backup.DriveBackupState
import io.github.stopthinkingman.kirok.data.backup.DriveConfig
import io.github.stopthinkingman.kirok.data.backup.DriveUpdates
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.PcBackup
import io.github.stopthinkingman.kirok.data.gdrive.DriveAuth
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import io.github.stopthinkingman.kirok.network.gdrive.UploadStatus
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import okhttp3.OkHttpClient
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID

/** M2: Drive backup engine (GDRIVE_BACKUP_PLAN §4.2) on real SQLite + a fake DriveStore. */
class DriveBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Stored(
        val id: String, val name: String, val parents: List<String>, val props: Map<String, String>, val bytes: ByteArray?,
        var trashed: Boolean = false,
    )

    private class FakeDriveStore : DriveStore {
        val files = LinkedHashMap<String, Stored>()
        val sessionMetas = HashMap<String, UploadMeta>()
        var startUploads = 0
        var uploads = 0
        var archiveUploads = 0
        var audioUploads = 0
        var token: TokenResult = TokenResult.Ok("FAKE-TOKEN")
        var folderCreates = 0
        val getFileCalls = ArrayList<String>()
        val listQueries = ArrayList<String>()
        var uploadHandler: (suspend (String, UploadMeta, File, Long) -> UploadOutcome?)? = null
        /** Something happens while an audio file is on its way; then the sender asks whether it goes on, as after every chunk. */
        var meanwhile: (suspend () -> Unit)? = null
        var statusHandler: ((String, Long) -> UploadStatus)? = null
        private var ids = 0

        private fun nextId(prefix: String) = "$prefix-${++ids}"

        override suspend fun tokenState(): TokenResult = token
        override suspend fun account(): String = "FAKE-account@example.com"

        override suspend fun list(q: String, space: String): List<DriveFile> {
            listQueries += q
            val kind = when {
                q.contains("value='root'") -> "root"
                q.contains("value='archive'") -> "archive"
                q.contains("value='audio-root'") -> "audio-root"
                q.contains("value='audio'") -> "audio"
                else -> null
            }
            // Like Drive (G-3): `trashed = false` hides a trashed item itself, not what is inside a trashed folder.
            val live = q.contains("trashed = false")
            return files.values.filter { (kind == null || it.props["kirokKind"] == kind) && !(live && it.trashed) }.map {
                DriveFile(it.id, it.name, it.bytes?.size?.toString() ?: "0", "", it.parents, it.props, it.trashed)
            }
        }

        override suspend fun getFile(id: String): DriveFile? {
            getFileCalls += id
            val f = files[id] ?: return null
            return DriveFile(f.id, f.name, null, "", f.parents, f.props, f.trashed)
        }

        override suspend fun createFolder(name: String, parent: String?, props: Map<String, String>): String {
            folderCreates++
            val id = nextId("FAKE-folder")
            files[id] = Stored(id, name, listOfNotNull(parent), props, null)
            return id
        }

        fun rootFolders(): List<Stored> = files.values.filter { it.props["kirokKind"] == "root" }

        override suspend fun startUpload(meta: UploadMeta, size: Long): String {
            startUploads++
            val session = "FAKE-session-${startUploads}"
            sessionMetas[session] = meta
            return session
        }

        fun complete(meta: UploadMeta, file: File): UploadOutcome.Done {
            val id = nextId("FAKE-file")
            files[id] = Stored(id, meta.name, meta.parents.orEmpty(), meta.appProperties, file.readBytes())
            uploads++
            when (meta.appProperties["kirokKind"]) {
                "audio" -> audioUploads++
                else -> archiveUploads++
            }
            return UploadOutcome.Done(id, file.length())
        }

        override suspend fun uploadFrom(
            sessionUri: String, file: File, offset: Long, deadlineMs: Long, canContinue: suspend () -> Boolean,
        ): UploadOutcome {
            val meta = sessionMetas.getValue(sessionUri)
            uploadHandler?.invoke(sessionUri, meta, file, offset)?.let { return it }
            if (meta.appProperties["kirokKind"] == "audio") meanwhile?.let { it(); if (!canContinue()) return UploadOutcome.Incomplete(100) }
            return complete(meta, file)
        }

        override suspend fun uploadStatus(sessionUri: String, size: Long): UploadStatus =
            statusHandler?.invoke(sessionUri, size) ?: UploadStatus.Resume(0)

        override suspend fun download(id: String, dest: File, have: Long): Long = error("unused")
        override suspend fun delete(id: String) { files.remove(id) }

        fun seedArchive(device: String, createdMs: Long, id: String = "seed-$device-$createdMs") {
            files[id] = Stored(id, "Kirok-백업-$createdMs.kirokbackup", emptyList(), mapOf(
                "kirokKind" to "archive", "device" to device, "createdMs" to createdMs.toString(), "recordings" to "1",
            ), null)
        }

        fun seedAudio(
            sha: String, keyId: String, parents: List<String> = emptyList(), id: String = "seed-audio-$sha-$keyId", trashed: Boolean = false,
        ) {
            files[id] = Stored(id, sha, parents, mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to keyId), null, trashed)
        }
    }

    private class Harness(val tmp: TemporaryFolder, val db: BackupTestDb, val store: FakeDriveStore = FakeDriveStore()) {
        val workDir = File(tmp.root, "gdrive")
        val stateFile = File(workDir, "state.json")
        val stageRoot = File(tmp.root, "stages")
        val device = DeviceInfo("a".repeat(32), "FAKE 기기")
        var cfg = DriveConfig(device = device, plainOk = true)
        var archivesWritten = 0
        var clockNow = 1_000L
        var rows: List<AudioCandidate> = emptyList()
        var needsReconnect = false
        val lock = Mutex()
        val part = File(workDir, DriveBackup.AUDIO_PART)
        val waiting get() = DriveBackupState.load(stateFile).audioPending

        val updates = object : DriveUpdates {
            override suspend fun onTry(nowMs: Long) {}
            override suspend fun onFolderId(id: String) { cfg = cfg.copy(folderId = id) }
            override suspend fun onSeqOnly(seq: Long) { cfg = cfg.copy(lastSeq = seq) }
            override suspend fun onUploaded(seq: Long, fingerprint: String, nowMs: Long) {
                cfg = cfg.copy(lastSeq = seq, lastFp = fingerprint, lastOkMs = nowMs)
            }
            override suspend fun onNeedsReconnect(value: Boolean) { needsReconnect = value }
        }

        suspend fun writeArchive(file: File, key: BackupCrypto.Keyed?): ArchiveResult {
            archivesWritten++
            val stage = ObjectStaging(File(stageRoot, "s-${UUID.randomUUID()}"))
            try {
                val (units, globals) = BackupSnapshots.exportAll(
                    BackupExporter(db, stage, { null }, emptyList(), includePhotos = false, includeVoice = cfg.includeVoice), null,
                )
                val m = BackupSnapshots.manifest(units.map { it.ref }, globals, device, clockNow, ByteArray(4))
                file.outputStream().use { raw ->
                    val out = BackupEncryption.sink(raw, key != null, key)
                    BackupArchive.write(out, m, { sha -> stage.file(sha).takeIf(File::isFile)?.inputStream() }, emptyList())
                    if (key != null) out.close() else out.flush()
                }
                return ArchiveResult(
                    m.counts.recordings,
                    DriveBackup.archiveFingerprint(units.map { it.ref.objectSha }, globals.all(), key != null, BackupCrypto.keyId(key)),
                )
            } finally {
                stage.dir.deleteRecursively()
            }
        }

        fun engine(
            audioPort: PcBackup.AudioPort? = null,
            metered: () -> Boolean = { false },
            route: () -> NetworkRoute = { if (metered()) NetworkRoute.METERED else NetworkRoute.WIFI },
            freeSpace: () -> Long = { Long.MAX_VALUE / 4 },
            storeOverride: DriveStore? = null,
        ) = DriveBackup(
            store = storeOverride ?: store,
            archive = { f, k -> writeArchive(f, k) },
            audio = audioPort,
            seq = { db.count("SELECT CAST(value AS INTEGER) FROM backup_meta WHERE key = 'dirty_seq'") },
            stateFile = stateFile,
            workDir = workDir,
            config = { cfg },
            updates = updates,
            clock = { clockNow },
            route = route,
            freeSpace = freeSpace,
            audioRows = { rows },
            lock = lock,
        )

        fun close() = db.close()
    }

    private fun db(vararg audio: ByteArray = emptyArray()): BackupTestDb {
        val d = BackupTestDb()
        audio.forEachIndexed { i, a -> recording(d, i + 1L, sha = BackupFormat.sha256(a), uri = "content://media/external/audio/media/${i + 1}") }
        return d
    }

    private fun audioPort(byUri: Map<String, ByteArray>): PcBackup.AudioPort = object : PcBackup.AudioPort {
        override suspend fun allowed(sizeBytes: Long) = true
        override fun open(uri: String): InputStream? = byUri[uri]?.let { ByteArrayInputStream(it) }
    }

    private fun audioRows(db: BackupTestDb): List<AudioCandidate> = db.query(
        "SELECT audioSha256, mediaUri, sizeBytes, mimeType FROM recordings WHERE deletedAtMs IS NULL AND audioSha256 IS NOT NULL AND mediaUri NOT LIKE 'kirok-restored:%'",
    ).map {
        AudioCandidate(it["audioSha256"] as String, it["mediaUri"] as String, (it["sizeBytes"] as Number).toLong(), "audio/mp4")
    }

    @Test
    fun nothingChangedUploadsNothing() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val first = h.engine().run()
        assertTrue(first is DriveBackup.Outcome.Done && first.archiveUploaded)
        assertEquals(1, h.store.archiveUploads)
        assertEquals(1, h.archivesWritten)
        h.store.archiveUploads = 0
        val second = h.engine().run()
        second as DriveBackup.Outcome.Done
        assertFalse(second.archiveUploaded)
        assertEquals(0, h.store.archiveUploads)
        assertEquals(1, h.archivesWritten)
        h.close()
    }

    @Test
    fun scanOnlyChangeAdvancesSeqWithoutUploading() = runBlocking {
        val d = db()
        recording(d, 1)
        d.exec("INSERT INTO watch_sources (id, kind, mode, volume, relativePath, displayName, recursive, enabled, cutoffMs, cutoffPreset, autoProcess, approvedListOnly, createdAtMs) VALUES (1, 'MEDIASTORE', 'WATCH', 'external_primary', 'Recordings/Voice Recorder/', '음성', 1, 1, 1, 'NOW', 1, 0, 1)")
        val h = Harness(tmp, d)
        h.engine().run()
        assertEquals(1, h.store.archiveUploads)
        val seqBefore = h.cfg.lastSeq
        d.exec("UPDATE watch_sources SET lastScanMs = 123 WHERE id = 1")
        val seqAfter = d.count("SELECT CAST(value AS INTEGER) FROM backup_meta WHERE key = 'dirty_seq'")
        assertTrue(seqAfter != seqBefore)
        h.store.archiveUploads = 0
        val out = h.engine().run()
        out as DriveBackup.Outcome.Done
        assertFalse(out.archiveUploaded)
        assertEquals("archive written and fingerprint checked", 2, h.archivesWritten)
        assertEquals("same content fingerprint → not uploaded", 0, h.store.archiveUploads)
        assertEquals("seq still advances", seqAfter, h.cfg.lastSeq)
        h.close()
    }

    @Test
    fun editUploadsOnceAndEditDuringUploadIsUploadedNextRun() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.engine().run()
        assertEquals(1, h.store.archiveUploads)
        d.exec("UPDATE recordings SET userNote = '바뀜' WHERE id = 1")
        h.engine().run()
        assertEquals(2, h.store.archiveUploads)

        // an edit that lands while the archive is uploading stays dirty for the next run
        var edited = false
        h.store.uploadHandler = { _, meta, file, _ ->
            if (!edited && meta.appProperties["kirokKind"] == "archive" && meta.appProperties["recordings"] == "1") {
                edited = true
                d.exec("UPDATE recordings SET userNote = '업로드 중' WHERE id = 1")
            }
            null
        }
        d.exec("UPDATE recordings SET userNote = '세 번째' WHERE id = 1")
        h.engine().run()
        assertTrue(edited)
        val seqNow = d.count("SELECT CAST(value AS INTEGER) FROM backup_meta WHERE key = 'dirty_seq'")
        assertTrue("lastSeq < dirty_seq after concurrent edit", h.cfg.lastSeq < seqNow)
        val before = h.store.archiveUploads
        h.engine().run()
        assertEquals(before + 1, h.store.archiveUploads)
        h.close()
    }

    @Test
    fun emptySnapshotGuardBlocksUntilConfirmedManual() = runBlocking {
        val d = db()
        val h = Harness(tmp, d)
        h.store.seedArchive("b".repeat(32), 50)
        val blocked = h.engine().run()
        assertEquals(DriveBackup.Outcome.EmptyGuard, blocked)
        assertEquals(0, h.store.archiveUploads)
        assertFalse("pending file cleaned up", File(h.workDir, DriveBackup.PENDING_PLAIN).exists())
        val confirmed = h.engine().run(DriveBackup.Options(manual = true, confirmed = true))
        assertTrue(confirmed is DriveBackup.Outcome.Done && confirmed.archiveUploaded)
        assertEquals(1, h.store.archiveUploads)
        h.close()
    }

    @Test
    fun retentionKeepsNewestFivePerDeviceAndLeavesOtherDevices() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val mine = h.device.id
        for (n in 1L..6L) h.store.seedArchive(mine, n, id = "mine-$n")
        h.store.seedArchive("b".repeat(32), 1, id = "other-1")
        val out = h.engine().run()
        assertTrue(out is DriveBackup.Outcome.Done && out.archiveUploaded)
        val remaining = h.store.files.values.filter { it.props["kirokKind"] == "archive" && it.props["device"] == mine }
        assertEquals(5, remaining.size)
        assertEquals(setOf("3", "4", "5", "6", "1000"), remaining.map { it.props["createdMs"] }.toSet())
        assertTrue("other device's archive is untouched", h.store.files.containsKey("other-1"))
        h.close()
    }

    @Test
    fun lostKeyNeverWritesPlaintext() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(backupKeyStored = true, backupKey = "", plainOk = true)
        val e = runCatching { h.engine().run() }.exceptionOrNull()
        assertTrue("got $e", e is BackupException.KeyLost)
        assertEquals(0, h.archivesWritten)
        assertEquals(0, h.store.archiveUploads)
        assertFalse(h.workDir.exists() && h.workDir.listFiles().orEmpty().any { it.name.startsWith("pending") })
        h.close()
    }

    @Test
    fun pendingUploadResumesSameFileWithoutReEncrypting() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") {
                first = false
                UploadOutcome.Incomplete(0)
            } else null
        }
        val r1 = h.engine().run()
        r1 as DriveBackup.Outcome.Done
        assertFalse(r1.archiveUploaded)
        val pendingFile = File(h.workDir, DriveBackup.pendingFileName(false))
        assertTrue("pending archive stays", pendingFile.isFile)
        val pendingBytes = pendingFile.readBytes()
        val sessionCount = h.store.startUploads
        assertEquals(1, h.archivesWritten)
        val saved = DriveBackupState.load(h.stateFile).pending
        assertNotNull(saved)
        assertNotNull("session URI saved right away", saved!!.sessionUri)

        val r2 = h.engine().run()
        r2 as DriveBackup.Outcome.Done
        assertTrue(r2.archiveUploaded)
        assertEquals("no second archive write/re-encryption", 1, h.archivesWritten)
        assertEquals("same session continued", sessionCount, h.store.startUploads)
        val uploaded = h.store.files.values.single { it.props["kirokKind"] == "archive" && it.name.startsWith("Kirok-") }
        assertTrue(uploaded.bytes!!.contentEquals(pendingBytes))
        assertNull(DriveBackupState.load(h.stateFile).pending)
        assertFalse(pendingFile.exists())
        h.close()
    }

    @Test
    fun pendingSessionInATrashedRootStartsOverInTheNewRoot() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") {
                first = false
                UploadOutcome.Incomplete(0)
            } else null
        }
        h.engine().run()
        val oldRoot = h.cfg.folderId!!
        assertEquals(oldRoot, DriveBackupState.load(h.stateFile).pending!!.parent)
        // The user trashes the folder between runs; the old session would still finish (Complete) into it.
        h.store.files.getValue(oldRoot).trashed = true
        h.store.statusHandler = { _, _ -> UploadStatus.Complete("FAKE-into-trashed", 1L) }
        val r2 = h.engine().run()
        r2 as DriveBackup.Outcome.Done
        assertTrue(r2.archiveUploaded)
        val newRoot = h.cfg.folderId!!
        assertTrue(newRoot != oldRoot)
        assertEquals("a new session was started", 2, h.store.startUploads)
        val archive = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(listOf(newRoot), archive.parents)
        assertEquals(1, h.archivesWritten)
        h.close()
    }

    @Test
    fun legacyPendingSessionWithoutFolderStartsOver() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") {
                first = false
                UploadOutcome.Incomplete(0)
            } else null
        }
        h.engine().run()
        val st = DriveBackupState.load(h.stateFile)
        DriveBackupState.save(h.stateFile, st.copy(pending = st.pending!!.copy(parent = null)))
        val r2 = h.engine().run()
        r2 as DriveBackup.Outcome.Done
        assertTrue(r2.archiveUploaded)
        assertEquals(2, h.store.startUploads)
        assertEquals(1, h.archivesWritten)
        h.close()
    }

    @Test
    fun lostPendingFileStartsOverFromScratch() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") {
                first = false
                UploadOutcome.Incomplete(0)
            } else null
        }
        h.engine().run()
        val pendingFile = File(h.workDir, DriveBackup.pendingFileName(false))
        assertTrue(pendingFile.isFile)
        assertTrue(pendingFile.delete())
        val r2 = h.engine().run()
        r2 as DriveBackup.Outcome.Done
        assertTrue(r2.archiveUploaded)
        assertEquals("a fresh archive was written", 2, h.archivesWritten)
        assertEquals(1, h.store.archiveUploads)
        h.close()
    }

    @Test
    fun audioAlreadyInCurrentAudioFolderIsSkipped() = runBlocking {
        val a = ByteArray(1001) { 1 }
        val sha = BackupFormat.sha256(a)
        val d = db(a)
        val h = Harness(tmp, d)
        val root = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        val audioRoot = h.store.createFolder("audio", root, mapOf("kirokKind" to "audio-root"))
        h.cfg = h.cfg.copy(includeAudio = true, folderId = root)
        h.rows = audioRows(d)
        h.store.seedAudio(sha, "plain", parents = listOf(audioRoot))
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a))).run()
        out as DriveBackup.Outcome.Done
        assertTrue(out.archiveUploaded)
        assertEquals(0, out.audioUploaded)
        assertEquals(0, out.audioPending)
        assertEquals("only the archive session started", 1, h.store.startUploads)
        assertEquals(0, h.store.audioUploads)
        h.close()
    }

    @Test
    fun audioInsideTrashedRootIsNotTreatedAsAlreadyUploaded() = runBlocking {
        val a = ByteArray(1201) { 1 }
        val sha = BackupFormat.sha256(a)
        val d = db(a)
        val h = Harness(tmp, d)
        // The cached root was trashed; its audio-root and audio file are not trashed themselves (G-3) and still match
        // `trashed = false` listings, but they must not count as uploaded.
        val oldRoot = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        val oldAudioRoot = h.store.createFolder("audio", oldRoot, mapOf("kirokKind" to "audio-root"))
        h.store.seedAudio(sha, "plain", parents = listOf(oldAudioRoot))
        h.store.files.getValue(oldRoot).trashed = true
        h.cfg = h.cfg.copy(includeAudio = true, folderId = oldRoot)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a))).run()
        out as DriveBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        assertEquals(1, h.store.audioUploads)
        val newRootId = h.cfg.folderId!!
        assertTrue(newRootId != oldRoot)
        val newAudioRoot = h.store.files.values.single { it.props["kirokKind"] == "audio-root" && it.id != oldAudioRoot }
        assertEquals(listOf(newRootId), newAudioRoot.parents)
        val newAudio = h.store.files.values.single { it.props["kirokKind"] == "audio" && it.id != "seed-audio-$sha-plain" }
        assertEquals(listOf(newAudioRoot.id), newAudio.parents)
        h.close()
    }

    @Test
    fun trashedAudioFileInLiveFolderIsUploadedAgain() = runBlocking {
        val a = ByteArray(1301) { 2 }
        val sha = BackupFormat.sha256(a)
        val d = db(a)
        val h = Harness(tmp, d)
        val root = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        val audioRoot = h.store.createFolder("audio", root, mapOf("kirokKind" to "audio-root"))
        h.store.seedAudio(sha, "plain", parents = listOf(audioRoot), trashed = true)
        h.cfg = h.cfg.copy(includeAudio = true, folderId = root)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a))).run()
        out as DriveBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        assertEquals(1, h.store.audioUploads)
        assertEquals(root, h.cfg.folderId)
        val live = h.store.files.values.filter { it.props["kirokKind"] == "audio" && !it.trashed }
        assertEquals(listOf(audioRoot), live.single().parents)
        assertTrue(h.store.listQueries.filter { it.contains("value='audio'") }.all { it.contains("trashed = false") })
        h.close()
    }

    @Test
    fun uploadedAudioCountsOnlyLiveFilesInTheLiveAudioFolder() {
        val sha = "b".repeat(64)
        fun f(id: String, parents: List<String>, trashed: Boolean = false, keyId: String = "plain") =
            DriveFile(id, sha, null, "", parents, mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to keyId), trashed)
        assertEquals(setOf(sha to "plain"), DriveBackup.uploadedAudio(listOf(f("1", listOf("A"))), "A"))
        assertEquals(emptySet<Pair<String, String>>(), DriveBackup.uploadedAudio(listOf(f("1", listOf("A"), trashed = true)), "A"))
        assertEquals(emptySet<Pair<String, String>>(), DriveBackup.uploadedAudio(listOf(f("1", listOf("OLD"))), "A"))
        assertEquals(emptySet<Pair<String, String>>(), DriveBackup.uploadedAudio(listOf(f("1", listOf("A"))), null))
        assertEquals(setOf(sha to "k1"), DriveBackup.uploadedAudio(listOf(f("1", listOf("A"), keyId = "k1")), "A"))
        val roots = listOf(
            DriveFile("trashed", "audio", null, "", listOf("R"), mapOf("kirokKind" to "audio-root"), trashed = true),
            DriveFile("other", "audio", null, "", listOf("OLD"), mapOf("kirokKind" to "audio-root")),
            DriveFile("live", "audio", null, "", listOf("R"), mapOf("kirokKind" to "audio-root")),
        )
        assertEquals("live", DriveBackup.liveAudioFolder(roots, "R"))
        assertEquals(null, DriveBackup.liveAudioFolder(roots.take(2), "R"))
    }

    @Test
    fun audioUploadsOnceAndRemovesTempFile() = runBlocking {
        val a = ByteArray(2002) { 7 }
        val sha = BackupFormat.sha256(a)
        val d = db(a)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a))).run()
        out as DriveBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        assertEquals(0, out.audioPending)
        val stored = h.store.files.values.single { it.props["kirokKind"] == "audio" }
        assertEquals(sha, stored.name)
        assertEquals(sha, stored.props["sha"])
        assertEquals("plain", stored.props["keyId"])
        assertTrue(stored.bytes!!.contentEquals(a))
        assertFalse(File(h.workDir, DriveBackup.AUDIO_PART).exists())
        assertNull(DriveBackupState.load(h.stateFile).audioPending)
        h.close()
    }

    // ---- the copy of a recording that waits for Google Drive

    private val one = ByteArray(333) { 9 }
    private val two = ByteArray(444) { 8 }
    private val both = audioPort(mapOf("content://media/external/audio/media/1" to one, "content://media/external/audio/media/2" to two))

    /** An upload of the first recording that stopped in the middle. */
    private suspend fun halfSent(manual: Boolean = false, change: DriveConfig.() -> DriveConfig = { this }): Harness {
        val d = db(one)
        val h = Harness(TemporaryFolder(tmp.root).apply { create() }, d)
        h.cfg = h.cfg.copy(includeAudio = true).change()
        h.rows = audioRows(d)
        h.store.uploadHandler = { _, meta, _, _ -> if (meta.appProperties["kirokKind"] == "audio") UploadOutcome.Incomplete(100) else null }
        assertEquals(1, (h.engine(both).run(DriveBackup.Options(manual = manual)) as DriveBackup.Outcome.Done).audioPending)
        assertTrue(h.part.isFile); assertNotNull(h.waiting)
        h.store.uploadHandler = null
        return h
    }

    private fun Harness.nothingLeft(what: String) {
        assertFalse("$what: the copy", part.exists()); assertNull("$what: its session", waiting)
        assertEquals(what, 0, store.audioUploads); close()
    }

    private val unwanted: Map<String, (Harness) -> Unit> = mapOf(
        "audio off" to { h -> h.cfg = h.cfg.copy(includeAudio = false) },
        "automatic off" to { h -> h.cfg = h.cfg.copy(autoOn = false) },
        "disconnected" to { h -> h.cfg = h.cfg.copy(connected = false) },
        "recording deleted" to { h -> h.rows = emptyList() },
        "deleted while off" to { h -> h.cfg = h.cfg.copy(includeAudio = false, autoOn = false); h.rows = emptyList() },
    )

    @Test
    fun aCopyNobodyWillSendIsRemovedByTheNextRun() = runBlocking {
        for ((what, change) in unwanted) { val h = halfSent(); change(h); h.engine(both).run(); h.nothingLeft(what) }
    }

    /** Without a run: automatic backup may be off for good. */
    @Test
    fun aCopyNobodyWillSendIsRemovedAtOnce() = runBlocking {
        for ((what, change) in unwanted) { val h = halfSent(); change(h); h.engine(both).tidy(); h.nothingLeft(what) }
    }

    @Test
    fun aCopyNobodyWillSendIsRemovedAlsoWhenTheRunFails() = runBlocking {
        val h = halfSent()
        h.rows = emptyList(); h.store.token = TokenResult.NeedsUser(null)
        assertEquals(DriveBackup.Outcome.NeedsReconnect, h.engine(both).run())
        h.nothingLeft("reconnect")
    }

    @Test
    fun aChangeWhileItIsSentStopsItAndLeavesNothing() = runBlocking {
        for ((what, change) in unwanted) {
            val h = Harness(TemporaryFolder(tmp.root).apply { create() }, db(one))
            h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
            h.store.meanwhile = { change(h) }
            assertEquals(what, 0, (h.engine(both).run() as DriveBackup.Outcome.Done).audioPending)
            h.nothingLeft(what)
        }
    }

    @Test
    fun theOthersGoOnWhenOneIsDeletedMeanwhile() = runBlocking {
        val h = Harness(tmp, db(one, two))
        h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
        val first = h.rows.first().sha256
        h.store.meanwhile = { h.rows = h.rows.filter { it.sha256 != first } }
        val r = h.engine(both).run() as DriveBackup.Outcome.Done
        assertEquals(1 to 0, r.audioUploaded to r.audioPending)
        assertEquals(listOf(BackupFormat.sha256(two)), h.store.files.values.filter { it.props["kirokKind"] == "audio" }.map { it.props["sha"] })
        assertFalse(h.part.exists()); assertNull(h.waiting)
        h.close()
    }

    @Test
    fun aCopyMadeWithAnotherPasswordIsRemovedAndMadeAgain() = runBlocking {
        val h = halfSent()
        val key = BackupCrypto.newKey("FAKE-password".toCharArray())
        h.cfg = h.cfg.copy(backupKeyStored = true, backupKey = key.encode())
        h.engine(both).tidy()
        assertFalse(h.part.exists()); assertNull(h.waiting)
        assertEquals(1, (h.engine(both).run() as DriveBackup.Outcome.Done).audioUploaded)
        assertEquals(listOf(BackupCrypto.keyId(key)), h.store.files.values.filter { it.props["kirokKind"] == "audio" }.map { it.props["keyId"] })
        h.close()
    }

    /** Set while a file is sent: the rest is not sent with the old one, and still waits. */
    @Test
    fun aNewPasswordWhileItIsSentStopsTheOldOne() = runBlocking {
        val h = Harness(tmp, db(one, two))
        h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
        h.store.meanwhile = { h.cfg = h.cfg.copy(backupKeyStored = true, backupKey = BackupCrypto.newKey("FAKE-password".toCharArray()).encode()) }
        val r = h.engine(both).run() as DriveBackup.Outcome.Done
        assertEquals(0 to 1, r.audioUploaded to r.audioPending)
        h.nothingLeft("password")
    }

    @Test
    fun aKeyThatCannotBeReadNowSaysNothingAboutTheCopy() = runBlocking {
        val h = halfSent()
        h.cfg = h.cfg.copy(backupKeyStored = true, backupKey = "")
        h.engine(both).tidy()
        assertTrue(h.part.isFile); assertNotNull(h.waiting); h.close()
    }

    @Test
    fun aCopyThatCannotBeDeletedIsTriedAgain() = runBlocking {
        val h = halfSent()
        // Something in its place that delete() refuses.
        assertTrue(h.part.delete()); assertTrue(File(h.part, "x").mkdirs())
        h.rows = emptyList()
        h.engine(both).tidy()
        assertTrue(h.part.exists()); assertNull("its session is forgotten all the same", h.waiting)
        assertTrue(h.engine(both).run() is DriveBackup.Outcome.Done)
        assertTrue(h.part.exists())
        File(h.part, "x").delete()
        h.engine(both).tidy()
        h.nothingLeft("the second time")
    }

    /** All of it arrived, but the last answer or the note about it was lost: the copy must not wait for ever. */
    @Test
    fun aCopyThatArrivedWithoutBeingNotedIsForgotten() = runBlocking {
        val h = halfSent()
        val p = h.waiting!!
        val folder = h.store.files.values.single { it.props["kirokKind"] == "audio-root" }.id
        h.store.seedAudio(p.sha, p.keyId, parents = listOf(folder))
        val started = h.store.startUploads
        val out = h.engine(both).run() as DriveBackup.Outcome.Done
        assertEquals(0 to 0, out.audioUploaded to out.audioPending)
        assertEquals("nothing is sent again", started, h.store.startUploads)
        h.nothingLeft("arrived")
    }

    /** The process ended while the copy was written, before anything was noted down. */
    @Test
    fun aCopyWithoutAnEntryIsALeftover() = runBlocking {
        val h = Harness(tmp, db(one))
        h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
        h.workDir.mkdirs(); h.part.writeBytes(one)
        h.engine(both).tidy()
        h.nothingLeft("no entry")
    }

    @Test
    fun aRecordingThatIsStillThereGoesOnWhereItStopped() = runBlocking {
        val h = halfSent()
        val session = h.waiting!!.sessionUri
        val started = h.store.startUploads
        val bytes = h.part.readBytes()
        h.engine(both).tidy()
        assertTrue(bytes.contentEquals(h.part.readBytes())); assertEquals(session, h.waiting!!.sessionUri)
        h.cfg = h.cfg.copy(restoreInProgress = true); h.rows = emptyList()
        h.engine(both).tidy(); h.engine(both).run()
        assertNotNull("a restore is writing the recordings", h.waiting)
        h.cfg = h.cfg.copy(restoreInProgress = false); h.rows = audioRows(h.db)
        assertEquals(1, (h.engine(both).run() as DriveBackup.Outcome.Done).audioUploaded)
        assertEquals(started, h.store.startUploads); assertFalse(h.part.exists())
        h.close()
    }

    /** "지금 백업" with automatic backup off goes on at the next one; it ends when automatic backup is turned on and off. */
    @Test
    fun aRunByHandGoesOnWithoutAutomaticBackup() = runBlocking {
        val h = halfSent(manual = true) { copy(autoOn = false) }
        val started = h.store.startUploads
        h.engine(both).tidy()
        assertNotNull(h.waiting)
        assertEquals(1, (h.engine(both).run(DriveBackup.Options(manual = true)) as DriveBackup.Outcome.Done).audioUploaded)
        assertEquals("the same session", started, h.store.startUploads)
        h.close()
        val off = halfSent(manual = true) { copy(autoOn = false) }
        off.cfg = off.cfg.copy(autoOn = true); off.engine(both).tidy(); assertNotNull(off.waiting)
        off.cfg = off.cfg.copy(autoOn = false); off.engine(both).tidy()
        off.nothingLeft("on and off")
    }

    /** From another engine, as in the app: it waits until the upload has stopped, and nothing is written again afterwards. */
    @Test
    fun cleaningUpWhileItIsSentWaitsForTheEnd() = runBlocking {
        for (forget in listOf(false, true)) {
            val h = Harness(TemporaryFolder(tmp.root).apply { create() }, db(one, two))
            h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
            val order = ArrayList<String>()
            var cleaning: Job? = null
            h.store.meanwhile = {
                h.cfg = if (forget) h.cfg.copy(connected = false) else h.cfg.copy(autoOn = false)
                cleaning = launch { with(h.engine(both)) { if (forget) forget() else tidy() }; order += "cleaned" }
                repeat(5) { yield() }
                assertTrue("not under its hands", h.part.isFile)
                order += "sent"
            }
            h.engine(both).run()
            cleaning!!.join()
            assertEquals(listOf("sent", "cleaned"), order)
            if (forget) assertFalse("nothing of the connection", h.workDir.exists())
            h.nothingLeft("forget $forget")
        }
    }

    /** Stopped by the system: the copy waits for the next run, unless it is not wanted any more. */
    @Test
    fun aStoppedRunKeepsWhatIsWanted() = runBlocking {
        for (deleted in listOf(false, true)) {
            val h = Harness(TemporaryFolder(tmp.root).apply { create() }, db(one))
            h.cfg = h.cfg.copy(includeAudio = true); h.rows = audioRows(h.db)
            val there = CompletableDeferred<Unit>()
            h.store.meanwhile = { there.complete(Unit); CompletableDeferred<Unit>().await() }
            val run = launch { h.engine(both).run() }
            there.await()
            if (deleted) h.rows = emptyList()
            run.cancelAndJoin()
            assertEquals(!deleted, h.part.exists()); assertEquals(!deleted, h.waiting != null)
            h.close()
        }
    }

    @Test
    fun everySwitchThatDecidesIsWatched() {
        val on = AppSettings(consentGiven = true, gdriveAccount = "FAKE@example.com", gdriveEnabled = true, gdriveAudio = true)
        for (s in listOf(
            on.copy(gdriveEnabled = false), on.copy(gdriveAudio = false), on.copy(gdriveAccount = ""), on.copy(consentGiven = false),
            on.copy(backupKeyStored = true), on.copy(backupKey = "FAKE"), on.copy(restoreInProgress = true),
        )) assertFalse(on.gdriveCopyRules == s.gdriveCopyRules)
        assertEquals(on.gdriveCopyRules, on.copy(gdriveLastTryMs = 5, gdriveFolderId = "FAKE").gdriveCopyRules)
        val main = File("src/main/java/io/github/stopthinkingman/kirok")
        assertTrue("distinctUntilChangedBy { it.gdriveCopyRules }.collect { runCatching { graph.backup.tidyDrive() } }" in File(main, "KirokApp.kt").readText())
        assertTrue("backup.tidyDrive()" in File(main, "data/repo/DeleteCoordinator.kt").readText())
        assertTrue("backup.forgetDrive()" in File(main, "ui/backup/BackupScreen.kt").readText())
    }

    @Test
    fun unreadableAudioDoesNotBlockTheFilesBehindIt() = runBlocking {
        val gone = ByteArray(300) { 1 }
        val kept = ByteArray(400) { 2 }
        val d = db(gone, kept)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/2" to kept))).run()
        out as DriveBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        assertEquals(0, out.audioPending)
        assertEquals(BackupFormat.sha256(kept), h.store.files.values.single { it.props["kirokKind"] == "audio" }.name)
        // Readable again: the next run sends it.
        val both = mapOf("content://media/external/audio/media/1" to gone, "content://media/external/audio/media/2" to kept)
        val next = h.engine(audioPort(both)).run() as DriveBackup.Outcome.Done
        assertEquals(1, next.audioUploaded)
        assertEquals(2, h.store.files.values.count { it.props["kirokKind"] == "audio" })
        h.close()
    }

    @Test
    fun anUnreadableFileKeepsTheHalfSentOneBehindIt() = runBlocking {
        val gone = ByteArray(300) { 1 }
        val kept = ByteArray(400) { 2 }
        val d = db(gone, kept)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val port = audioPort(mapOf("content://media/external/audio/media/2" to kept))
        h.store.uploadHandler = { _, meta, _, _ -> if (meta.appProperties["kirokKind"] == "audio") UploadOutcome.Incomplete(100) else null }
        val first = h.engine(port).run() as DriveBackup.Outcome.Done
        assertEquals(1, first.audioPending)
        val session = DriveBackupState.load(h.stateFile).audioPending!!.sessionUri
        val sessions = h.store.startUploads
        h.store.uploadHandler = null
        assertEquals(1, (h.engine(port).run() as DriveBackup.Outcome.Done).audioUploaded)
        assertEquals("session $session was continued", sessions, h.store.startUploads)
        h.close()
    }

    @Test
    fun driveNetworkErrorOrHoldIsNotTakenForAnUnreadableFile() = runBlocking {
        val a = ByteArray(300) { 1 }
        val b = ByteArray(400) { 2 }
        val d = db(a, b)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val port = audioPort(mapOf("content://media/external/audio/media/1" to a, "content://media/external/audio/media/2" to b))
        var audioCalls = 0
        fun failWith(e: Exception) {
            audioCalls = 0
            h.store.uploadHandler = { _, meta, _, _ -> if (meta.appProperties["kirokKind"] == "audio") { audioCalls++; throw e } else null }
        }
        failWith(DriveException.Offline(null))
        assertTrue(runCatching { h.engine(port).run() }.exceptionOrNull() is DriveException.Offline)
        assertEquals("the next file is not tried", 1, audioCalls)
        failWith(WifiOnlyHoldException())
        val held = h.engine(port).run() as DriveBackup.Outcome.Done
        assertEquals(2, held.audioPending)
        assertFalse(held.timedOut)
        assertEquals(1, audioCalls)
        h.store.uploadHandler = null
        assertEquals(2, (h.engine(port).run() as DriveBackup.Outcome.Done).audioUploaded)
        h.close()
    }

    @Test
    fun followUpOnlyRepeatsWhatAnotherRunCanSend() {
        val wifi = NetworkRoute.WIFI
        val metered = NetworkRoute.METERED
        fun next(timedOut: Boolean, held: Boolean) = AudioFollowUp(timedOut, held)
        // Refused by the PC (audio off, full): no loop.
        assertFalse(next(false, false).onNetwork)
        assertFalse(next(false, false).soon(wifi, wifiOnly = false))
        // Waiting for Wi-Fi: only when it is already back.
        assertTrue(next(false, true).onNetwork)
        assertFalse(next(false, true).soon(metered, wifiOnly = false))
        assertTrue(next(false, true).soon(wifi, wifiOnly = true))
        // Cut off by the time limit.
        assertTrue(next(true, false).soon(wifi, wifiOnly = true))
    }

    @Test
    fun deleteEachReportsFailuresAndGoesOn() = runBlocking {
        val deleted = mutableListOf<String>()
        val failed = DriveBackup.deleteEach(listOf("a", "b", "c")) { if (it == "b") error("503") else deleted += it }
        assertEquals(1, failed)
        assertEquals(listOf("a", "c"), deleted)
    }

    @Test
    fun audioHashMismatchIsNeverUploadedOrRetried() = runBlocking {
        val a = ByteArray(500) { 2 }
        val b = ByteArray(500) { 3 }
        val sha = BackupFormat.sha256(a)
        val d = db(a)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val port = audioPort(mapOf("content://media/external/audio/media/1" to b))
        val out = h.engine(port).run()
        out as DriveBackup.Outcome.Done
        assertTrue(out.archiveUploaded)
        assertEquals(0, out.audioUploaded)
        assertEquals(0, h.store.audioUploads)
        assertEquals("mismatch", DriveBackupState.load(h.stateFile).skip[sha])
        assertFalse(File(h.workDir, DriveBackup.AUDIO_PART).exists())
        assertEquals(1, h.store.startUploads)
        // second run: still skipped, no upload attempt
        h.engine(port).run()
        assertEquals(0, h.store.audioUploads)
        assertEquals(1, h.store.startUploads)
        h.close()
    }

    @Test
    fun audioPastDeadlineIsReportedPending() = runBlocking {
        val a = ByteArray(300) { 4 }
        val d = db(a)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a))).run(
            DriveBackup.Options(deadlineMs = h.clockNow - 1),
        )
        out as DriveBackup.Outcome.Done
        assertTrue(out.archiveUploaded)
        assertEquals(0, out.audioUploaded)
        assertEquals(1, out.audioPending)
        assertTrue("the time limit continues soon", out.timedOut)
        assertEquals("audio session not started", 1, h.store.startUploads)
        h.close()
    }

    @Test
    fun audioHeldOnMeteredNetwork() = runBlocking {
        val a = ByteArray(300) { 5 }
        val d = db(a)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true)
        h.rows = audioRows(d)
        val out = h.engine(audioPort(mapOf("content://media/external/audio/media/1" to a)), metered = { true }).run()
        out as DriveBackup.Outcome.Done
        assertTrue(out.archiveUploaded)
        assertEquals(0, out.audioUploaded)
        assertEquals(1, out.audioPending)
        assertFalse("waiting for Wi-Fi arms no timer", out.timedOut)
        assertEquals(1, h.store.startUploads)
        assertEquals(0, h.store.audioUploads)
        h.close()
    }

    @Test
    fun needsUserMarksReconnectAndUploadsNothing() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val auth = object : DriveAuth {
            override suspend fun token(): TokenResult = TokenResult.NeedsUser(null)
            override suspend fun invalidate(token: String) {}
            override suspend fun disconnect() {}
        }
        val out = h.engine(storeOverride = DriveClient(OkHttpClient(), auth)).run()
        assertEquals(DriveBackup.Outcome.NeedsReconnect, out)
        assertEquals(0, h.store.uploads)
        assertEquals(0, h.archivesWritten)
        assertTrue("gdrive_needs_reconnect flagged", h.needsReconnect)
        h.close()
    }


    @Test
    fun missingCachedRootFolderIsReplaced() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(folderId = "FAKE-deleted-root") // files.get → 404
        val out = h.engine().run()
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertTrue("FAKE-deleted-root" in h.store.getFileCalls)
        val root = h.store.rootFolders().single()
        assertTrue(root.id != "FAKE-deleted-root")
        assertEquals("new root id is cached", root.id, h.cfg.folderId)
        val archive = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(listOf(root.id), archive.parents)
        h.close()
    }

    @Test
    fun trashedCachedRootFolderIsReplacedByANewFolder() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val old = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        h.store.files.getValue(old).trashed = true
        h.cfg = h.cfg.copy(folderId = old)
        val out = h.engine().run()
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals(listOf(old), h.store.getFileCalls)
        assertEquals(2, h.store.folderCreates)
        val fresh = h.cfg.folderId!!
        assertTrue(fresh != old)
        assertFalse(h.store.files.getValue(fresh).trashed)
        val archive = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(listOf(fresh), archive.parents)
        h.close()
    }

    @Test
    fun trashedCachedRootFallsBackToAnotherLiveRoot() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val old = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        val other = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        h.store.files.getValue(old).trashed = true
        h.cfg = h.cfg.copy(folderId = old)
        val out = h.engine().run()
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals(2, h.store.folderCreates)
        assertEquals(other, h.cfg.folderId)
        val archive = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(listOf(other), archive.parents)
        h.close()
    }

    @Test
    fun liveCachedRootFolderIsVerifiedAndReused() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val rootId = h.store.createFolder("Kirok 백업", null, mapOf("kirokKind" to "root"))
        h.cfg = h.cfg.copy(folderId = rootId)
        val out = h.engine().run()
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals("verified once per run", listOf(rootId), h.store.getFileCalls)
        assertEquals(1, h.store.folderCreates)
        assertEquals(rootId, h.cfg.folderId)
        val archive = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(listOf(rootId), archive.parents)
        // The next run verifies again (the user may have trashed it in between).
        recording(d, 2)
        h.store.files.getValue(rootId).trashed = true
        val out2 = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue("got $out2", out2 is DriveBackup.Outcome.Done && out2.archiveUploaded)
        assertEquals(listOf(rootId, rootId), h.store.getFileCalls)
        assertTrue(h.cfg.folderId != rootId)
        h.close()
    }

    @Test
    fun unavailableAuthCarriesReasonAndUploadsNothing() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.store.token = TokenResult.Unavailable("auth_10")
        val out = h.engine().run()
        assertEquals(DriveBackup.Outcome.Unavailable("auth_10"), out)
        assertEquals(0, h.store.uploads)
        assertEquals(0, h.archivesWritten)
        h.close()
    }

    // ---- Review P1 #1: plaintext consent withdrawn (password set) while a plaintext archive is pending ----

    private val newPassword = "FAKE-new-password"

    private fun Harness.setPassword(): BackupCrypto.Keyed {
        val k = BackupCrypto.newKey(newPassword.toCharArray(), iterations = 1_000)
        cfg = cfg.copy(backupKeyStored = true, backupKey = k.encode(), plainOk = false)
        return k
    }

    /** Recordings count after a full verified read with [password] (throws when it cannot be restored). */
    private fun restoredRecordings(bytes: ByteArray, password: String?): Int =
        BackupArchive.read(BackupArchive.openPlain(ByteArrayInputStream(bytes)) { password?.toCharArray() }).manifest.counts.recordings

    private fun assertOnlyEncryptedArchiveFromNewKey(h: Harness, oldPlain: ByteArray, oldSession: String?, touched: List<String>) {
        if (oldSession != null) assertFalse("old plaintext session never resumed/queried", oldSession in touched)
        val archives = h.store.files.values.filter { it.props["kirokKind"] == "archive" }
        assertEquals(1, archives.size)
        val a = archives.single()
        assertFalse("old plaintext bytes never uploaded", a.bytes!!.contentEquals(oldPlain))
        assertTrue(BackupCrypto.isEncrypted(a.bytes))
        assertEquals("1", a.props["encrypted"])
        assertTrue(a.name.endsWith(".enc"))
        assertEquals(1, restoredRecordings(a.bytes, newPassword))
        assertTrue(runCatching { restoredRecordings(a.bytes, "FAKE-wrong") }.isFailure)
        assertFalse("old plaintext pending file removed", File(h.workDir, DriveBackup.pendingFileName(false)).exists())
        assertNull(DriveBackupState.load(h.stateFile).pending)
    }

    @Test
    fun wifiOnlyHoldsArchiveAndAudioOnUnmeteredMobile() = runBlocking {
        val a = ByteArray(300) { 5 }
        val d = db(a)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(includeAudio = true, wifiOnly = true)
        h.rows = audioRows(d)
        val port = audioPort(mapOf("content://media/external/audio/media/1" to a))
        assertEquals(DriveBackup.Outcome.Held, h.engine(port, route = { NetworkRoute.UNMETERED_OTHER }).run())
        assertEquals(0, h.store.startUploads)
        // The archive went out on Wi-Fi, then the phone moved to 5G before the audio.
        var route = NetworkRoute.WIFI
        h.store.uploadHandler = { _, _, _, _ -> route = NetworkRoute.UNMETERED_OTHER; null }
        val out = h.engine(port, route = { route }).run() as DriveBackup.Outcome.Done
        assertTrue(out.archiveUploaded)
        assertEquals(1, out.audioPending)
        assertEquals(0, h.store.audioUploads)
        // Switch off: unmetered mobile carries the audio as before.
        h.cfg = h.cfg.copy(wifiOnly = false)
        assertEquals(1, (h.engine(port, route = { NetworkRoute.UNMETERED_OTHER }).run() as DriveBackup.Outcome.Done).audioUploaded)
        h.close()
    }

    // ---- "Wi‑Fi에서만" while the network changes: the real DriveClient against a small Drive on MockWebServer

    /** Folders, resumable sessions and files of one Drive. Every request is recorded before it is answered. */
    private class DriveServer : AutoCloseable {
        val server = MockWebServer()
        val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()
        @Volatile var net = TestNet.WIFI
        @Volatile var onRequest: (Int, RecordedRequest) -> Unit = { _, _ -> }
        @Volatile var override: (RecordedRequest) -> MockResponse? = { null }
        val files = java.util.concurrent.ConcurrentHashMap<String, Stored>()
        private class Session(val meta: UploadMeta, val total: Long) { val bytes = java.io.ByteArrayOutputStream(); var fileId: String? = null }
        private val sessions = LinkedHashMap<String, Session>()
        val sessionCount get() = sessions.size
        private var ids = 0
        private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        private val auth = object : DriveAuth {
            override suspend fun token(): TokenResult { onToken(); return TokenResult.Ok("FAKE-TOKEN") }
            override suspend fun invalidate(token: String) { invalidated++ }
            override suspend fun disconnect() = Unit
        }
        var onToken: () -> Unit = {}
        var invalidated = 0
        var onSleep: () -> Unit = {}

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
                    requests += request
                    onRequest(requests.size - 1, request)
                    override(request)?.let { return it }
                    answer(request)
                }
            }
            server.start()
        }

        fun of(kind: String) = files.values.filter { it.props["kirokKind"] == kind }
        fun sent() = requests.count { it.sends() }

        private fun ok(body: String) = MockResponse().setBody(body)
        private fun describe(f: Stored) = json.encodeToString(DriveFile.serializer(), DriveFile(f.id, f.name, "0", "", f.parents, f.props, f.trashed))

        private fun answer(r: RecordedRequest): MockResponse {
            val url = r.requestUrl!!
            val path = url.encodedPath
            return when {
                path == "/upload/drive/v3/files" -> {
                    val id = "s${sessions.size + 1}"
                    sessions[id] = Session(json.decodeFromString(UploadMeta.serializer(), r.body.readUtf8()), r.getHeader("X-Upload-Content-Length")!!.toLong())
                    MockResponse().setHeader("Location", server.url("/session/$id").toString())
                }
                path.startsWith("/session/") -> {
                    val s = sessions.getValue(path.substringAfterLast('/'))
                    val range = r.getHeader("Content-Range")!!.removePrefix("bytes ")
                    if (!range.startsWith("*")) {
                        assertEquals("chunks continue where the session stands", s.bytes.size().toLong(), range.substringBefore('-').toLong())
                        s.bytes.write(r.body.readByteArray())
                    }
                    if (s.bytes.size().toLong() == s.total) {
                        val id = s.fileId ?: "file-${++ids}".also {
                            s.fileId = it
                            files[it] = Stored(it, s.meta.name, s.meta.parents.orEmpty(), s.meta.appProperties, s.bytes.toByteArray())
                        }
                        ok("""{"id":"$id"}""")
                    } else MockResponse().setResponseCode(308).apply { if (s.bytes.size() > 0) setHeader("Range", "bytes=0-${s.bytes.size() - 1}") }
                }
                r.method == "POST" -> {
                    val m = json.decodeFromString(UploadMeta.serializer(), r.body.readUtf8())
                    val id = "folder-${++ids}"
                    files[id] = Stored(id, m.name, m.parents.orEmpty(), m.appProperties, null)
                    ok("""{"id":"$id"}""")
                }
                path == "/drive/v3/files" -> {
                    val q = url.queryParameter("q")!!
                    val kind = Regex("value='([a-z-]+)'").find(q)!!.groupValues[1]
                    ok("""{"files":[${of(kind).filter { !it.trashed }.joinToString(",") { describe(it) }}]}""")
                }
                r.method == "DELETE" -> { files.remove(path.substringAfterLast('/')); MockResponse().setResponseCode(204) }
                else -> files[path.substringAfterLast('/')]?.let { ok(describe(it)) } ?: MockResponse().setResponseCode(404).setBody("{}")
            }
        }

        fun client(h: Harness, chunk: Long) = DriveClient(
            OkHttpClient(), auth, server.url("/drive/v3").toString(), server.url("/upload/drive/v3").toString(),
            sleep = { onSleep() }, gate = SendGate { UploadPolicy.bridgeAllowed(net.route, h.cfg.wifiOnly) }, chunkSize = chunk,
        )

        override fun close() = server.shutdown()
    }

    /** One recording with audio; archive and audio each take several chunks. */
    private inner class WifiOnlyRun : AutoCloseable {
        val a = ByteArray(2_500) { (it % 97).toByte() }
        val d = db(a)
        val drive = DriveServer()
        private val dir = TemporaryFolder(tmp.root).apply { create() }
        val h = Harness(dir, d).apply { cfg = cfg.copy(includeAudio = true, wifiOnly = true); rows = audioRows(d) }
        private val port = audioPort(mapOf("content://media/external/audio/media/1" to a))

        suspend fun run() = h.engine(port, route = { drive.net.route }, storeOverride = drive.client(h, chunk = 1_000)).run()

        fun waits(o: DriveBackup.Outcome) = o == DriveBackup.Outcome.Held || o is DriveBackup.Outcome.Done && o.audioPending > 0

        fun assertComplete(where: String) {
            assertEquals(where, 1, drive.of("root").size)
            assertEquals(where, 1, drive.of("audio-root").size)
            assertEquals(where, 1, drive.of("archive").size)
            assertTrue(where, drive.of("audio").single().bytes!!.contentEquals(a))
            assertEquals("$where: every session was finished", 2, drive.sessionCount)
            val st = DriveBackupState.load(h.stateFile)
            assertNull(where, st.pending)
            assertNull(where, st.audioPending)
        }

        override fun close() { h.close(); drive.close() }
    }

    /** The network changes at every possible point: before the first request and while each request is being answered. */
    @Test
    fun wifiOnlySendsNothingMoreAfterTheChangeAndResumesTheSameSessions() = runBlocking {
        val all = WifiOnlyRun().use { r -> assertEquals(1, (r.run() as DriveBackup.Outcome.Done).audioUploaded); r.assertComplete("plain run"); r.drive.requests.toList() }
        assertTrue("several chunks each", all.count { it.method == "PUT" } >= 5)
        val last = all.indexOfLast { it.sends() }
        for (blocked in TestNet.BLOCKED) for (at in -1..last) WifiOnlyRun().use { r ->
            val where = "$blocked after request $at (${all.getOrNull(at)?.requestLine})"
            if (at < 0) r.drive.net = blocked
            r.drive.onRequest = { i, _ -> if (i == at) r.drive.net = blocked }
            val out = r.run()
            assertEquals(where, 0, r.drive.requests.drop(at + 1).count { it.sends() })
            if (at < last) assertTrue("$where: $out", r.waits(out))
            assertFalse(where, r.h.needsReconnect)
            val archives = r.h.archivesWritten
            r.drive.onRequest = { _, _ -> }
            r.drive.net = TestNet.ALLOWED[(at + 1) % 2]
            if (at < last) assertTrue(where, r.run() is DriveBackup.Outcome.Done)
            r.assertComplete(where)
            if (archives > 0) assertEquals("$where: the pending archive is continued", 1, r.h.archivesWritten)
        }
    }

    @Test
    fun wifiOnlyCreatesNoFolderWhileBlocked() = runBlocking {
        for (blocked in TestNet.BLOCKED) WifiOnlyRun().use { r ->
            // Everything uploaded once; then the root is trashed and the unchanged content asks for a new one.
            assertTrue(r.run() is DriveBackup.Outcome.Done)
            r.drive.files.values.forEach { it.trashed = true }
            val before = r.drive.sent()
            r.drive.net = blocked
            val out = r.h.engine(null, route = { r.drive.net.route }, storeOverride = r.drive.client(r.h, 1_000)).run(DriveBackup.Options(manual = true))
            assertEquals(DriveBackup.Outcome.Held, out)
            assertEquals(before, r.drive.sent())
            assertEquals(1, r.drive.of("root").size)
            assertNotNull(DriveBackupState.load(r.h.stateFile).pending)
            r.drive.net = TestNet.WIFI
            assertTrue((r.run() as DriveBackup.Outcome.Done).archiveUploaded)
            assertEquals(1, r.drive.of("root").count { !it.trashed })
        }
    }

    @Test
    fun wifiOnlyIsAskedAgainAfterBackoffAndTokenRefresh() = runBlocking {
        for (blocked in TestNet.BLOCKED) for (code in listOf(503, 429, 401)) for (nth in 1..4) WifiOnlyRun().use { r ->
            val where = "$blocked $code on send $nth"
            var refused = 0
            r.drive.override = { q -> if (q.sends() && r.drive.sent() == nth) { refused++; MockResponse().setResponseCode(code).setBody("{}") } else null }
            r.drive.onSleep = { r.drive.net = blocked } // the backoff wait
            r.drive.onToken = { if (r.drive.invalidated > 0) r.drive.net = blocked } // the token refresh
            assertTrue(where, r.waits(r.run()))
            assertEquals(1, refused)
            assertEquals(where, nth, r.drive.sent())
            assertFalse(where, r.h.needsReconnect)
            r.drive.override = { null }; r.drive.onSleep = {}; r.drive.onToken = {}
            r.drive.net = TestNet.WIFI
            assertTrue(where, r.run() is DriveBackup.Outcome.Done)
            r.assertComplete(where)
        }
    }

    @Test
    fun wifiOnlyLostConnectionIsAWaitAndSwitchOffIsUnchanged() = runBlocking {
        WifiOnlyRun().use { r ->
            r.drive.override = { q ->
                if (q.requestUrl!!.encodedPath == "/upload/drive/v3/files") {
                    r.drive.net = TestNet.UNMETERED_MOBILE
                    MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                } else null
            }
            assertEquals(DriveBackup.Outcome.Held, r.run())
            // Still on Wi-Fi: an error to retry, as before.
            r.drive.net = TestNet.WIFI
            r.drive.override = { q -> if (q.requestUrl!!.encodedPath == "/upload/drive/v3/files") MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }
            assertTrue(runCatching { r.run() }.exceptionOrNull() is DriveException.Offline)
            r.drive.override = { null }
        }
        WifiOnlyRun().use { r ->
            r.h.cfg = r.h.cfg.copy(wifiOnly = false)
            r.drive.net = TestNet.UNMETERED_MOBILE
            assertEquals(1, (r.run() as DriveBackup.Outcome.Done).audioUploaded)
            r.assertComplete("switch off")
        }
    }

    @Test
    fun heldPlaintextArchiveIsDiscardedWhenPasswordIsSet() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.cfg = h.cfg.copy(wifiOnly = true)
        var metered = true
        val held = h.engine(metered = { metered }).run(DriveBackup.Options(manual = true))
        assertEquals(DriveBackup.Outcome.Held, held)
        val plainFile = File(h.workDir, DriveBackup.pendingFileName(false))
        val oldPlain = plainFile.readBytes()
        val pending = DriveBackupState.load(h.stateFile).pending!!
        assertEquals(false, pending.encrypted)
        assertEquals(DriveBackup.PLAIN, pending.keyId)
        assertEquals(0, h.store.startUploads)

        h.setPassword()
        metered = false
        val touched = ArrayList<String>()
        h.store.uploadHandler = { s, _, f, _ -> touched += s; assertFalse(f.readBytes().contentEquals(oldPlain)); null }
        val out = h.engine(metered = { metered }).run(DriveBackup.Options(manual = true))
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals("rewritten with the new key", 2, h.archivesWritten)
        assertEquals(1, h.store.startUploads)
        assertOnlyEncryptedArchiveFromNewKey(h, oldPlain, null, touched)
        h.close()
    }

    @Test
    fun plaintextResumableSessionIsNotResumedWhenPasswordIsSet() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") { first = false; UploadOutcome.Incomplete(0) } else null
        }
        h.engine().run()
        val oldPlain = File(h.workDir, DriveBackup.pendingFileName(false)).readBytes()
        val oldSession = DriveBackupState.load(h.stateFile).pending!!.sessionUri!!

        h.setPassword()
        val touched = ArrayList<String>()
        var plainBytesSent = 0L
        // The old session would happily finish (Complete) or resume if it were asked.
        h.store.statusHandler = { s, _ -> touched += s; UploadStatus.Complete("FAKE-old-plain", 1L) }
        h.store.uploadHandler = { s, _, f, off ->
            touched += s
            if (s == oldSession) plainBytesSent += f.length() - off
            null
        }
        val out = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals("0 more bytes of the old plaintext", 0L, plainBytesSent)
        assertEquals(2, h.archivesWritten)
        assertEquals(2, h.store.startUploads)
        assertOnlyEncryptedArchiveFromNewKey(h, oldPlain, oldSession, touched)
        h.close()
    }

    @Test
    fun legacyPendingWithoutKeyRecordIsRewritten() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        var first = true
        h.store.uploadHandler = { _, meta, _, _ ->
            if (first && meta.appProperties["kirokKind"] == "archive") { first = false; UploadOutcome.Incomplete(0) } else null
        }
        h.engine().run()
        val st = DriveBackupState.load(h.stateFile)
        val oldSession = st.pending!!.sessionUri!!
        DriveBackupState.save(h.stateFile, st.copy(pending = st.pending!!.copy(encrypted = null, keyId = null)))
        val touched = ArrayList<String>()
        h.store.statusHandler = { s, _ -> touched += s; UploadStatus.Resume(0) }
        h.store.uploadHandler = { s, _, _, _ -> touched += s; null }
        val out = h.engine().run()
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertFalse(oldSession in touched)
        assertEquals(2, h.archivesWritten)
        assertEquals(1, h.store.files.values.count { it.props["kirokKind"] == "archive" })
        h.close()
    }

    @Test
    fun pendingWithAnotherKeyIsRewrittenWithTheCurrentKey() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        val old = BackupCrypto.newKey("FAKE-old-password".toCharArray(), iterations = 1_000)
        h.cfg = h.cfg.copy(backupKeyStored = true, backupKey = old.encode(), plainOk = false, wifiOnly = true)
        assertEquals(DriveBackup.Outcome.Held, h.engine(metered = { true }).run(DriveBackup.Options(manual = true)))
        assertEquals(BackupCrypto.keyId(old), DriveBackupState.load(h.stateFile).pending!!.keyId)
        h.setPassword()
        val out = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals(2, h.archivesWritten)
        val a = h.store.files.values.single { it.props["kirokKind"] == "archive" }
        assertEquals(1, restoredRecordings(a.bytes!!, newPassword))
        h.close()
    }

    // ---- Review P1 #2: same content, but the root / archive is gone from Drive ----

    private fun liveArchivesIn(h: Harness, root: String) =
        h.store.files.values.filter { it.props["kirokKind"] == "archive" && !it.trashed && it.parents == listOf(root) }

    private suspend fun assertReuploadedIntoNewRoot(h: Harness, oldRoot: String?) {
        val out = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        val root = h.cfg.folderId!!
        if (oldRoot != null) assertTrue(root != oldRoot)
        assertFalse(h.store.files.getValue(root).trashed)
        val live = liveArchivesIn(h, root)
        assertEquals("exactly one restorable archive in the live root", 1, live.size)
        assertEquals(1, restoredRecordings(live.single().bytes!!, null))
        // Nothing changed since: the next manual run finds it and uploads nothing.
        val before = h.store.archiveUploads
        val again = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue(again is DriveBackup.Outcome.Done && !again.archiveUploaded)
        assertEquals(before, h.store.archiveUploads)
        assertEquals(1, liveArchivesIn(h, root).size)
    }

    @Test
    fun sameContentIsUploadedAgainWhenTheRootWasTrashed() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.engine().run()
        val oldRoot = h.cfg.folderId!!
        h.store.files.getValue(oldRoot).trashed = true // the archive inside still matches `trashed = false` (G-3)
        assertReuploadedIntoNewRoot(h, oldRoot)
        h.close()
    }

    @Test
    fun sameContentIsUploadedAgainWhenTheRootWasDeleted() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.engine().run()
        val oldRoot = h.cfg.folderId!!
        h.store.files.values.removeIf { it.id == oldRoot || oldRoot in it.parents } // files.get → 404
        assertReuploadedIntoNewRoot(h, oldRoot)
        h.close()
    }

    @Test
    fun sameContentIsUploadedAgainWhenOnlyTheArchiveWasTrashed() = runBlocking {
        val d = db()
        recording(d, 1)
        val h = Harness(tmp, d)
        h.engine().run()
        val root = h.cfg.folderId!!
        h.store.files.values.single { it.props["kirokKind"] == "archive" }.trashed = true
        val out = h.engine().run(DriveBackup.Options(manual = true))
        assertTrue("got $out", out is DriveBackup.Outcome.Done && out.archiveUploaded)
        assertEquals(root, h.cfg.folderId)
        assertEquals(1, liveArchivesIn(h, root).size)
        h.close()
    }

    @Test
    fun hasLiveArchiveNeedsSameDeviceFingerprintAndLiveRoot() {
        fun f(parents: List<String>, fp: String? = "F", device: String = "D", trashed: Boolean = false) = DriveFile(
            "x", "n", "0", "", parents, buildMap { put("device", device); fp?.let { put("fp", it) } }, trashed,
        )
        assertTrue(DriveBackup.hasLiveArchive(listOf(f(listOf("R"))), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(listOf(f(listOf("old"))), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(listOf(f(listOf("R"), trashed = true)), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(listOf(f(listOf("R"), fp = null)), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(listOf(f(listOf("R"), fp = "G")), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(listOf(f(listOf("R"), device = "E")), "R", "D", "F"))
        assertFalse(DriveBackup.hasLiveArchive(emptyList(), "R", "D", "F"))
    }

    private fun Harness.passwordIsSet() {
        cfg = cfg.copy(backupKeyStored = true, backupKey = BackupCrypto.newKey("FAKE-new-password".toCharArray(), iterations = 1_000).encode(), plainOk = false)
    }
    private fun Harness.archives() = store.files.values.filter { it.props["kirokKind"] == "archive" }

    /** A password set while the plain archive is on its way: that one stops, or goes again, and an encrypted one is sent. */
    @Test
    fun aPasswordSetWhileTheArchiveIsSentStopsThePlainOne() = runBlocking {
        for (arrived in listOf(false, true)) {
            val d = db(); recording(d, 1)
            File(tmp.root, "gdrive").deleteRecursively()
            val h = Harness(tmp, d)
            var asked: Boolean? = null
            val store = object : DriveStore by h.store {
                override suspend fun uploadFrom(sessionUri: String, file: File, offset: Long, deadlineMs: Long, canContinue: suspend () -> Boolean): UploadOutcome {
                    if (asked == null) {
                        h.passwordIsSet()
                        asked = canContinue()
                        if (!arrived) return UploadOutcome.Incomplete(100)
                    }
                    return h.store.uploadFrom(sessionUri, file, offset, deadlineMs, canContinue)
                }
            }
            val out = h.engine(storeOverride = store).run() as DriveBackup.Outcome.Done
            assertEquals(false, asked)
            assertTrue(out.archiveUploaded)
            assertEquals(listOf("1" to true), h.archives().map { it.props["encrypted"] to BackupCrypto.isEncrypted(it.bytes!!) })
            h.close()
        }
    }

    /** The clock was ahead when the older ones were made. */
    @Test
    fun theBackupJustMadeIsNotTidiedAway() = runBlocking {
        val d = db(); recording(d, 1); val h = Harness(tmp, d)
        for (n in 1L..5L) h.store.seedArchive(h.device.id, 10_000L + n)
        assertTrue((h.engine().run() as DriveBackup.Outcome.Done).archiveUploaded)
        assertEquals(setOf("1000", "10005", "10004", "10003", "10002"), h.archives().map { it.props["createdMs"] }.toSet())
        h.close()
    }

    /** "Drive 백업 삭제" while an archive waits to be sent on: what is made next shows the recordings as they are then. */
    @Test
    fun aDeletedBackupDoesNotComeBack() = runBlocking {
        val d = db(); recording(d, 1); recording(d, 2); val h = Harness(tmp, d)
        h.store.uploadHandler = { _, _, _, _ -> UploadOutcome.Incomplete(0) }
        h.engine().run()
        val old = DriveBackupState.load(h.stateFile).pending!!
        h.store.uploadHandler = null
        d.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id = 2")
        assertEquals(0, h.engine().deleteBackups { h.store.files.keys.toList() })
        assertTrue(h.store.files.isEmpty())
        h.cfg = h.cfg.copy(folderId = null)
        h.engine().run()
        assertFalse(h.archives().single().props[DriveBackup.APP_FINGERPRINT] == old.fingerprint)
        h.close()
    }
}
