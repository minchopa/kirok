package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupArchive
import io.github.stopthinkingman.kirok.data.backup.BackupCrypto
import io.github.stopthinkingman.kirok.data.backup.BackupEncryption
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.backup.DriveRestore
import io.github.stopthinkingman.kirok.data.backup.DriveRestoreRules
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreStaging
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import io.github.stopthinkingman.kirok.network.gdrive.UploadStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/** M4 non-device parts: open-lambda staging, Drive preview rules, audio decrypt/SHA checks, password inherit. */
class DriveRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun archiveFile(encrypted: Boolean): Pair<File, BackupCrypto.Keyed?> {
        val db = BackupTestDb()
        recording(db, 1)
        val stage = ObjectStaging(tmp.newFolder())
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(db, stage, { null }, emptyList(), false), null)
        val m = BackupSnapshots.manifest(units.map { it.ref }, globals, DeviceInfo("0".repeat(32), "FAKE"), 1_000L, ByteArray(4))
        val key = if (encrypted) BackupCrypto.newKey("FAKE-pass-1234".toCharArray(), iterations = 1000) else null
        val f = tmp.newFile("gdrive-test.kirokbackup" + if (encrypted) ".enc" else "")
        f.outputStream().use { raw ->
            val out = BackupEncryption.sink(raw, key != null, key)
            BackupArchive.write(out, m, { sha -> stage.file(sha).inputStream() }, emptyList())
            if (key != null) out.close() else out.flush()
        }
        db.close()
        return f to key
    }

    private class FakeAudioDriveStore(private val files: Map<String, ByteArray>) : DriveStore {
        override suspend fun tokenState(): TokenResult = TokenResult.Ok("FAKE-TOKEN")
        override suspend fun account(): String = "FAKE-account@example.com"
        override suspend fun list(q: String, space: String): List<DriveFile> = error("unused")
        override suspend fun getFile(id: String): DriveFile? = error("unused")
        override suspend fun createFolder(name: String, parent: String?, props: Map<String, String>): String = error("unused")
        override suspend fun startUpload(meta: UploadMeta, size: Long): String = error("unused")
        override suspend fun uploadFrom(
            sessionUri: String, file: File, offset: Long, deadlineMs: Long, canContinue: suspend () -> Boolean,
        ): UploadOutcome = error("unused")
        override suspend fun uploadStatus(sessionUri: String, size: Long): UploadStatus = error("unused")
        override suspend fun download(id: String, dest: File, have: Long): Long {
            val bytes = files.getValue(id)
            val start = have.toInt().coerceIn(0, bytes.size)
            dest.parentFile?.mkdirs()
            java.io.FileOutputStream(dest, start > 0).use { it.write(bytes, start, bytes.size - start) }
            return dest.length()
        }
        override suspend fun delete(id: String) = error("unused")
    }

    @Test
    fun openLambdaStagesFileWithoutContentResolver() {
        val (f, _) = archiveFile(encrypted = false)
        val audioDir = tmp.newFolder("audio")
        val x = RestoreStaging(tmp.newFolder("restore")).stageFile({ f.inputStream() }, null, wantAudio = false, audioDest = audioDir)
        assertEquals(x.manifest.snapshotId, RestoreStaging(tmp.newFolder()).snapshotOf(x.dir))
        assertEquals(1, x.manifest.counts.recordings)
        assertTrue(File(x.objects, x.manifest.units.single().objectSha).isFile)
    }

    @Test
    fun encryptedStageDerivesKeyAndInheritsOnlyWhenNoStoredKey() {
        val (f, original) = archiveFile(encrypted = true)
        val password = "FAKE-pass-1234".toCharArray()
        val x = RestoreStaging(tmp.newFolder("restore")).stageFile({ f.inputStream() }, password, wantAudio = false, audioDest = tmp.newFolder("audio"))
        assertEquals(1, x.manifest.counts.recordings)
        val derived = BackupCrypto.keyedFromHeader(f.inputStream(), password)
        assertNotNull(derived)
        assertEquals(BackupCrypto.keyId(original), BackupCrypto.keyId(derived))
        assertArrayEquals(original!!.key, derived!!.key)
        val wrong = BackupCrypto.keyedFromHeader(f.inputStream(), "FAKE-wrong-pass".toCharArray())
        assertNotNull(wrong)
        assertFalse("wrong password derives different key bytes", wrong!!.key.contentEquals(original!!.key))
        assertNotNull(DriveRestoreRules.inheritKey(storedKeyStored = false, derived))
        assertNull("an already stored key is never replaced", DriveRestoreRules.inheritKey(storedKeyStored = true, derived))
    }

    @Test
    fun previewDriveBranchRules() {
        assertEquals("원본 오디오는 Google Drive에 따로 보관됩니다", DriveRestoreRules.audioLine(fromDrive = true, previewAudio = 0))
        assertEquals("원본 오디오 3개", DriveRestoreRules.audioLine(fromDrive = false, previewAudio = 3))
        assertEquals("원본 오디오 0개 (이 백업에는 오디오가 없습니다)", DriveRestoreRules.audioLine(false, 0))
        assertTrue(DriveRestoreRules.showDriveAudioOption(fromDrive = true, driveAudio = true))
        assertFalse(DriveRestoreRules.showDriveAudioOption(true, false))
        assertFalse(DriveRestoreRules.showDriveAudioOption(false, true))
        assertTrue(DriveRestoreRules.defaultDownloadAudio(fromPc = false, fromDrive = true, previewAudio = 0, driveAudio = true))
        assertFalse(DriveRestoreRules.defaultDownloadAudio(false, true, 0, false))
        assertTrue(DriveRestoreRules.defaultDownloadAudio(true, false, 3, false))
        assertFalse("이 백업을 이어서 사용 is PC-only", DriveRestoreRules.showContinueSet(fromPc = false, emptyDevice = true))
        assertTrue(DriveRestoreRules.showContinueSet(true, true))
        assertTrue("checkbox checked → download = true", DriveRestoreRules.downloadAudioFor(checkbox = true, fromPc = false, fromDrive = true))
        assertFalse(DriveRestoreRules.downloadAudioFor(checkbox = false, fromPc = false, fromDrive = true))
    }

    @Test
    fun restoreOnlyConnectedDeviceStillDownloadsDriveAudio() {
        val s = AppSettings(consentGiven = true, gdriveAccount = "FAKE-account@example.com", gdriveEnabled = false)
        assertTrue(s.gdriveConnected)
        assertFalse(s.gdriveBackupActive)
        assertTrue(DriveRestoreRules.downloadFromDrive(download = true, gdriveConnected = s.gdriveConnected))
        assertFalse(DriveRestoreRules.downloadFromDrive(download = false, gdriveConnected = s.gdriveConnected))
    }

    @Test
    fun keyIdMismatchSkipsAudioAndAcceptedIdsFollowStoredKey() {
        val sha = "a".repeat(64)
        val other = DriveFile("id-1", "x", null, "", appProperties = mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to "other"))
        val plain = DriveFile("id-2", "x", null, "", appProperties = mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to "plain"))
        assertEquals(DriveRestoreRules.AudioChoice(null, true), DriveRestoreRules.selectAudio(listOf(other), sha, setOf("plain")))
        assertEquals(DriveRestoreRules.AudioChoice(plain, false), DriveRestoreRules.selectAudio(listOf(other, plain), sha, setOf("plain")))
        assertEquals(DriveRestoreRules.AudioChoice(other, false), DriveRestoreRules.selectAudio(listOf(other), sha, setOf("other")))

        val key = BackupCrypto.newKey("FAKE-pass-1234".toCharArray(), iterations = 1000)
        val accepted = DriveRestoreRules.acceptedKeyIds(storedKeyStored = true, storedKey = key.encode())
        assertTrue("plain" in accepted)
        assertTrue(BackupCrypto.keyId(key) in accepted)
        assertEquals(setOf("plain"), DriveRestoreRules.acceptedKeyIds(storedKeyStored = true, storedKey = ""))
    }

    @Test
    fun audioRestoreDecryptsAndVerifiesSha() = runBlocking {
        val plaintext = ByteArray(4096) { (it * 3 % 251).toByte() }
        val sha = BackupFormat.sha256(plaintext)
        val dir = tmp.newFolder("audio")
        val file = DriveFile("FAKE-audio-plain", sha, null, "", appProperties = mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to "plain"))
        val store = FakeAudioDriveStore(mapOf("FAKE-audio-plain" to plaintext))
        assertTrue(DriveRestore.restoreAudio(store, file, sha, null, dir))
        assertArrayEquals(plaintext, File(dir, sha).readBytes())
        assertFalse(File(dir, "$sha.gdrive.part").exists())

        val key = BackupCrypto.newKey("FAKE-pass-1234".toCharArray(), iterations = 1000)
        val keyId = BackupCrypto.keyId(key)
        val encrypted = ByteArrayOutputStream().also { bos ->
            BackupCrypto.encrypt(bos, key).use { it.write(plaintext) }
        }.toByteArray()
        val encFile = DriveFile("FAKE-audio-enc", "$sha.$keyId.enc", null, "", appProperties = mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to keyId))
        val encDir = tmp.newFolder("audio-enc")
        val encStore = FakeAudioDriveStore(mapOf("FAKE-audio-enc" to encrypted))
        assertTrue(DriveRestore.restoreAudio(encStore, encFile, sha, key, encDir))
        assertArrayEquals(plaintext, File(encDir, sha).readBytes())
    }

    @Test
    fun decryptedShaMismatchLeavesNothingConnected() = runBlocking {
        val expected = ByteArray(2048) { 1 }
        val wrong = ByteArray(2048) { 2 }
        val sha = BackupFormat.sha256(expected)
        val key = BackupCrypto.newKey("FAKE-pass-1234".toCharArray(), iterations = 1000)
        val keyId = BackupCrypto.keyId(key)
        val encryptedWrong = ByteArrayOutputStream().also { bos ->
            BackupCrypto.encrypt(bos, key).use { it.write(wrong) }
        }.toByteArray()
        val file = DriveFile("FAKE-audio-bad", "$sha.$keyId.enc", null, "", appProperties = mapOf("kirokKind" to "audio", "sha" to sha, "keyId" to keyId))
        val store = FakeAudioDriveStore(mapOf("FAKE-audio-bad" to encryptedWrong))
        val dir = tmp.newFolder("audio-bad")
        assertFalse(DriveRestore.restoreAudio(store, file, sha, key, dir))
        assertFalse(File(dir, sha).exists())
        assertFalse(File(dir, "$sha.part").exists())
        assertFalse(File(dir, "$sha.gdrive.part").exists())
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }

    /** The PC may have what Google Drive has only under another password, or damaged. */
    @Test
    fun thePcIsAskedWhenDriveDidNotHelp() {
        assertFalse(DriveRestoreRules.asksPc(restoredFromDrive = true))
        assertTrue(DriveRestoreRules.asksPc(restoredFromDrive = false))
    }
}
