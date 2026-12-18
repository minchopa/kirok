package io.github.stopthinkingman.kirok.data.backup

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * `.kirokbackup.enc` (BACKUP_PLAN §5.4, D-2): header (`KIROKENC1`, salt 16 B, iterations, chunk size, nonce prefix 8 B)
 * followed by the ZIP stream cut into chunks, each sealed with AES-256-GCM. Nonce = prefix ‖ chunk number (4 B), AAD =
 * header ‖ last-chunk flag: dropping the tail (truncation), reordering or swapping chunks all fail authentication.
 * Key = PBKDF2-HMAC-SHA256 (600,000 rounds), only `javax.crypto` (no new dependency).
 */
object BackupCrypto {
    val MAGIC = "KIROKENC1".toByteArray(Charsets.US_ASCII)
    const val ITERATIONS = 600_000
    const val CHUNK = 64 * 1024
    const val SALT = 16
    const val PREFIX = 8
    const val TAG_BITS = 128
    private const val TAG = TAG_BITS / 8
    private const val MIN_ITERATIONS = 1_000
    private const val MAX_ITERATIONS = 10_000_000
    const val MIN_PASSWORD = 8
    private val HEADER = MAGIC.size + SALT + 4 + 4 + PREFIX

    /** Derived key + the salt/rounds it came from (so a stored key still matches the password, §5.4). */
    class Keyed(val salt: ByteArray, val iterations: Int, val key: ByteArray) {
        fun encode(): String = java.util.Base64.getEncoder().encodeToString(
            ByteBuffer.allocate(4 + salt.size + key.size).putInt(iterations).put(salt).put(key).array(),
        )

        companion object {
            fun decode(s: String): Keyed? = runCatching {
                val b = ByteBuffer.wrap(java.util.Base64.getDecoder().decode(s))
                val rounds = b.int
                val salt = ByteArray(SALT).also { b.get(it) }
                val key = ByteArray(32).also { b.get(it) }
                Keyed(salt, rounds, key)
            }.getOrNull()
        }
    }

    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun newKey(password: CharArray, iterations: Int = ITERATIONS, random: SecureRandom = SecureRandom()): Keyed {
        val salt = ByteArray(SALT).also(random::nextBytes)
        return Keyed(salt, iterations, deriveKey(password, salt, iterations))
    }

    fun isEncrypted(head: ByteArray): Boolean = head.size >= MAGIC.size && head.copyOf(MAGIC.size).contentEquals(MAGIC)

    /** Key identifier (§3.2): first 16 hex chars of sha256(salt), or "plain" without a key. */
    fun keyId(k: Keyed?): String {
        if (k == null) return "plain"
        val digest = MessageDigest.getInstance("SHA-256").digest(k.salt)
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Reads an encrypted file's header and derives its key from [password] (null for a plain ZIP). */
    fun keyedFromHeader(input: InputStream, password: CharArray): Keyed? {
        val din = DataInputStream(input)
        val header = ByteArray(HEADER)
        try { din.readFully(header) } catch (e: EOFException) { return null }
        if (!isEncrypted(header)) return null
        val b = ByteBuffer.wrap(header, MAGIC.size, HEADER - MAGIC.size)
        val salt = ByteArray(SALT).also { b.get(it) }
        val rounds = b.int
        b.int
        b.get(ByteArray(PREFIX))
        if (rounds !in MIN_ITERATIONS..MAX_ITERATIONS) return null
        return Keyed(salt, rounds, deriveKey(password, salt, rounds))
    }

    /** Wraps [out]: everything written is encrypted; [OutputStream.close] seals the last chunk (required). */
    fun encrypt(out: OutputStream, k: Keyed, chunk: Int = CHUNK, random: SecureRandom = SecureRandom()): OutputStream {
        require(chunk in 1024..(1 shl 20))
        val prefix = ByteArray(PREFIX).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).put(k.salt).putInt(k.iterations).putInt(chunk).put(prefix).array()
        out.write(header)
        return SealingStream(out, SecretKeySpec(k.key, "AES"), header, prefix, chunk)
    }

    /** Reads the header, derives the key from [password] and returns the plaintext stream. */
    fun decrypt(input: InputStream, password: CharArray): InputStream = decrypt(input) { salt, rounds -> deriveKey(password, salt, rounds) }

    fun decrypt(input: InputStream, key: (ByteArray, Int) -> ByteArray): InputStream {
        val din = DataInputStream(input)
        val header = ByteArray(HEADER)
        try { din.readFully(header) } catch (e: EOFException) { throw BackupException.NotABackup() }
        if (!isEncrypted(header)) throw BackupException.NotABackup()
        val b = ByteBuffer.wrap(header, MAGIC.size, HEADER - MAGIC.size)
        val salt = ByteArray(SALT).also { b.get(it) }
        val rounds = b.int
        val chunk = b.int
        val prefix = ByteArray(PREFIX).also { b.get(it) }
        if (rounds !in MIN_ITERATIONS..MAX_ITERATIONS || chunk !in 1024..(1 shl 20)) throw BackupException.NotABackup()
        return OpeningStream(din, SecretKeySpec(key(salt, rounds), "AES"), header, prefix, chunk)
    }

    private fun nonce(prefix: ByteArray, n: Int) = ByteBuffer.allocate(12).put(prefix).putInt(n).array()

    private fun aad(header: ByteArray, last: Boolean) = header + byteArrayOf(if (last) 1 else 0)

    private class SealingStream(
        out: OutputStream, private val key: SecretKeySpec, private val header: ByteArray, private val prefix: ByteArray, private val chunk: Int,
    ) : FilterOutputStream(out) {
        private val buf = ByteArray(chunk)
        private var len = 0
        private var n = 0
        private var closed = false

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, l: Int) {
            var o = off
            var left = l
            while (left > 0) {
                // A full buffer is sealed only once more data arrives: the last chunk must carry the "last" flag.
                if (len == chunk) seal(false)
                val take = minOf(left, chunk - len)
                System.arraycopy(b, o, buf, len, take)
                len += take; o += take; left -= take
            }
        }

        private fun seal(last: Boolean) {
            if (n == Int.MAX_VALUE) throw IOException("too many chunks")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(prefix, n)))
            c.updateAAD(aad(header, last))
            out.write(c.doFinal(buf, 0, len))
            n++
            len = 0
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            seal(true)
            out.close()
        }
    }

    private class OpeningStream(
        private val input: DataInputStream, private val key: SecretKeySpec, private val header: ByteArray, private val prefix: ByteArray, chunk: Int,
    ) : InputStream() {
        private val sealed = chunk + TAG
        private var next: ByteArray? = readSealed()
        private var plain = ByteArray(0)
        private var pos = 0
        private var n = 0
        private var done = false

        private fun readSealed(): ByteArray? {
            val out = ByteArrayOutputStream(sealed)
            val b = ByteArray(sealed)
            var got = 0
            while (got < sealed) {
                val r = input.read(b, got, sealed - got)
                if (r < 0) break
                got += r
            }
            if (got == 0) return null
            out.write(b, 0, got)
            return out.toByteArray()
        }

        private fun fill(): Boolean {
            if (done) return false
            val cur = next ?: throw BackupException.WrongPassword() // no last chunk: truncated
            if (cur.size < TAG) throw BackupException.WrongPassword()
            next = if (cur.size == sealed) readSealed() else null
            val last = next == null
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(prefix, n)))
            c.updateAAD(aad(header, last))
            plain = try { c.doFinal(cur) } catch (e: AEADBadTagException) { throw BackupException.WrongPassword() }
            pos = 0
            n++
            if (last) done = true
            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= plain.size) if (!fill()) return -1
            val take = minOf(len, plain.size - pos)
            System.arraycopy(plain, pos, b, off, take)
            pos += take
            return take
        }

        override fun close() = input.close()
    }
}
