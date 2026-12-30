package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** Pure Drive restore rules (GDRIVE_BACKUP_PLAN §4.5), JVM-tested. */
object DriveRestoreRules {
    const val OTHER_KEY_MESSAGE_PREFIX = "다른 암호로 백업된 오디오 "

    fun audioLine(fromDrive: Boolean, previewAudio: Int): String =
        if (fromDrive) "원본 오디오는 Google Drive에 따로 보관됩니다"
        else if (previewAudio > 0) "원본 오디오 ${previewAudio}개"
        else "원본 오디오 0개 (이 백업에는 오디오가 없습니다)"

    fun showPcAudioOption(fromPc: Boolean, previewAudio: Int): Boolean = fromPc && previewAudio > 0

    fun showDriveAudioOption(fromDrive: Boolean, driveAudio: Boolean): Boolean = fromDrive && driveAudio

    fun defaultDownloadAudio(fromPc: Boolean, fromDrive: Boolean, previewAudio: Int, driveAudio: Boolean): Boolean =
        showPcAudioOption(fromPc, previewAudio) || showDriveAudioOption(fromDrive, driveAudio)

    fun showContinueSet(fromPc: Boolean, emptyDevice: Boolean): Boolean = fromPc && emptyDevice

    fun downloadAudioFor(checkbox: Boolean, fromPc: Boolean, fromDrive: Boolean): Boolean = checkbox && (fromPc || fromDrive)

    /** §4.5-5: restore-only connected devices (gdrive_enabled off) still download audio from Drive. */
    fun downloadFromDrive(download: Boolean, gdriveConnected: Boolean): Boolean = download && gdriveConnected

    fun acceptedKeyIds(storedKeyStored: Boolean, storedKey: String): Set<String> {
        val ids = linkedSetOf(PLAIN)
        val key = runCatching { BackupEncryption.folderKey(storedKeyStored, storedKey) }.getOrNull()
        if (key != null) ids += BackupCrypto.keyId(key)
        return ids
    }

    /** Google Drive has it not at all, damaged, or under another password: the PC may still have it. */
    fun asksPc(restoredFromDrive: Boolean): Boolean = !restoredFromDrive

    data class AudioChoice(val file: DriveFile?, val otherKey: Boolean)

    /** Among files for [sha], the first with an accepted keyId; [otherKey] tells that only other keys exist. */
    fun selectAudio(files: List<DriveFile>, sha: String, acceptedKeyIds: Set<String>): AudioChoice {
        val mine = files.filter { it.appProperties[DriveBackup.APP_SHA] == sha }
        val ok = mine.firstOrNull { (it.appProperties[DriveBackup.APP_KEY_ID] ?: PLAIN) in acceptedKeyIds }
        return AudioChoice(ok, ok == null && mine.isNotEmpty())
    }

    /** §4.5-4: adopt the restored file's key only when this device has no stored backup key yet. */
    fun inheritKey(storedKeyStored: Boolean, key: BackupCrypto.Keyed?): BackupCrypto.Keyed? =
        if (!storedKeyStored) key else null

    fun otherKeyMessage(count: Int): String = "$OTHER_KEY_MESSAGE_PREFIX${count}개"

    const val PLAIN = "plain"
}

/** Downloads and decrypts one Drive audio file into `restore/audio/<sha>` after verifying its SHA-256 (§4.5-5). */
object DriveRestore {
    /**
     * Returns true when [destDir]/[sha] holds the verified plaintext audio (then `relinkFromStaged` re-checks the SHA
     * and connects it). Any hash mismatch deletes the temporary files and returns false; a network error keeps the
     * `.gdrive.part` file for a Range resume and rethrows.
     */
    suspend fun restoreAudio(
        store: DriveStore, file: DriveFile, sha: String, key: BackupCrypto.Keyed?, destDir: File,
    ): Boolean {
        destDir.mkdirs()
        val part = File(destDir, "$sha.gdrive.part")
        val plainPart = File(destDir, "$sha.part")
        val dest = File(destDir, sha)
        val keyId = file.appProperties[DriveBackup.APP_KEY_ID] ?: DriveRestoreRules.PLAIN
        val have = if (part.isFile) part.length() else 0L
        store.download(file.id, part, have)
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val input: InputStream = if (keyId == DriveRestoreRules.PLAIN) {
                part.inputStream()
            } else {
                val k = key ?: run { part.delete(); return false }
                BackupCrypto.decrypt(part.inputStream()) { _, _ -> k.key }
            }
            input.use { ins ->
                FileOutputStream(plainPart).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > BackupArchive.MAX_AUDIO) throw BackupException.Corrupt("too_large")
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            val actual = with(BackupFormat) { md.digest().hex() }
            if (actual != sha) {
                part.delete()
                plainPart.delete()
                dest.delete()
                false
            } else {
                if (!plainPart.renameTo(dest)) {
                    dest.delete()
                    if (!plainPart.renameTo(dest)) {
                        plainPart.delete()
                        part.delete()
                        return false
                    }
                }
                part.delete()
                true
            }
        } catch (e: BackupException.WrongPassword) {
            part.delete()
            plainPart.delete()
            false
        } catch (e: BackupException.Corrupt) {
            part.delete()
            plainPart.delete()
            false
        } catch (e: java.io.IOException) {
            plainPart.delete()
            throw e
        }
    }

    /** Same files list for multiple placeholder rows (one list call per worker run, see §4.2-8/§4.5-5). */
    suspend fun audioFiles(store: DriveStore): List<DriveFile> = store.list(DriveBackup.AUDIO_Q, DriveBackup.SPACE)
}
