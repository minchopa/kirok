package io.github.stopthinkingman.kirok.data.backup

import java.io.OutputStream

/**
 * Encryption intent for file and folder backups. Once the user asked for a password, a missing or unreadable key is
 * [BackupException.KeyLost] (re-enter the password), never a plaintext file.
 */
object BackupEncryption {
    /**
     * Folder backup key. [keyStored]: an encrypted key is saved (the user chose a password); [decrypted]: what the
     * Keystore gave back ("" when it could not decrypt, e.g. after a device restore or a lock-screen change).
     */
    fun folderKey(keyStored: Boolean, decrypted: String): BackupCrypto.Keyed? {
        if (!keyStored) return null
        return decrypted.takeIf { it.isNotEmpty() }?.let(BackupCrypto.Keyed::decode) ?: throw BackupException.KeyLost()
    }

    /** File backup: [encrypt] survives screen re-creation, the key lives in memory only. */
    fun fileKey(encrypt: Boolean, key: BackupCrypto.Keyed?): BackupCrypto.Keyed? =
        if (!encrypt) null else key ?: throw BackupException.KeyLost()

    /** The stream an archive is written to; throws before writing anything when [encrypt] has no key. */
    fun sink(out: OutputStream, encrypt: Boolean, key: BackupCrypto.Keyed?): OutputStream =
        fileKey(encrypt, key)?.let { BackupCrypto.encrypt(out, it) } ?: out
}
