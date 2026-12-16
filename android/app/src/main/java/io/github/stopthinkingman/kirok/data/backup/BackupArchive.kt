package io.github.stopthinkingman.kirok.data.backup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `.kirokbackup` (BACKUP_PLAN §5.1): one ZIP file. `manifest.json` first, then `objects/<sha256>` and optional
 * `audio/<sha256>`, the snapshot manifest object LAST (a file cut short while writing has no manifest → refused).
 * Reading trusts nothing: only the three name shapes are accepted (zip-slip), every entry is hashed against its
 * name, sizes are counted while inflating (zip bomb) and the declared sizes are ignored.
 */
object BackupArchive {
    const val HEAD = "manifest.json"
    private val OBJECT = Regex("^objects/([0-9a-f]{64})$")
    private val AUDIO = Regex("^audio/([0-9a-f]{64})$")
    const val MAX_ENTRIES = 1_000_000
    const val MAX_HEAD = 64 * 1024L
    const val MAX_OBJECT = BackupFormat.MAX_UNIT_BYTES
    const val MAX_AUDIO = 2048L * 1024 * 1024
    const val EXTENSION = "kirokbackup"

    @Serializable
    data class Head(
        val kind: String = BackupFormat.KIND,
        val format: Int = BackupFormat.FORMAT,
        @SerialName("min_reader_format") val minReaderFormat: Int = 1,
        val encrypted: Boolean = false,
        /** Object hash of the snapshot manifest (raw JSON). */
        val snapshot: String = "",
    )

    class AudioEntry(val sha: String, val open: () -> InputStream)

    class Verified(
        val head: Head, val manifest: SnapshotManifest, val manifestSha: String, val objects: Set<String>, val audio: Set<String>,
        /** Real (counted) byte length of every entry, by hash. */
        val objectSizes: Map<String, Long> = emptyMap(),
        val audioSizes: Map<String, Long> = emptyMap(),
    )

    /**
     * Pass-2 limits (storage exhaustion): only [objects] are written (everything else is still hashed, never stored),
     * at most [maxBytes] in total, and the device keeps at least [reserveBytes] free while writing.
     */
    class ExtractLimits(
        val objects: Set<String>, val maxBytes: Long, val reserveBytes: Long, val freeSpace: () -> Long,
        /** Free space is asked again after every this many written bytes. */
        val checkEvery: Long = 4L * 1024 * 1024,
    )

    /** Counts what pass 2 writes; throws [BackupException.NoSpace] past the budget or the free-space reserve. */
    private class Meter(private val limits: ExtractLimits) {
        var written = 0L
            private set
        private var sinceCheck = 0L

        fun add(n: Int) {
            written += n
            sinceCheck += n
            if (written > limits.maxBytes) throw BackupException.NoSpace()
            if (sinceCheck >= limits.checkEvery) { sinceCheck = 0; check() }
        }

        fun check() { if (limits.freeSpace() < limits.reserveBytes) throw BackupException.NoSpace() }
    }

    /** Writes the archive; [objects] must hold every object of [manifest]. Audio whose bytes do not hash to its name aborts. */
    fun write(out: OutputStream, manifest: SnapshotManifest, objects: ObjectSource, audio: List<AudioEntry>) {
        val manifestBytes = BackupFormat.json.encodeToString(SnapshotManifest.serializer(), manifest).toByteArray()
        val manifestSha = BackupFormat.sha256(manifestBytes)
        val zip = ZipOutputStream(out)
        // Objects are gzip already and audio is compressed: store-level deflate (no CPU, no size pre-scan).
        zip.setLevel(Deflater.NO_COMPRESSION)
        fun entry(name: String, write: (OutputStream) -> Unit) {
            zip.putNextEntry(ZipEntry(name).apply { time = 0L })
            write(zip)
            zip.closeEntry()
        }
        entry(HEAD) { it.write(BackupFormat.json.encodeToString(Head.serializer(), Head(snapshot = manifestSha)).toByteArray()) }
        for (sha in manifest.objectHashes().sorted()) {
            val input = objects.open(sha) ?: throw BackupException.Corrupt("missing_object")
            entry("objects/$sha") { o -> input.use { it.copyTo(o, 64 * 1024) } }
        }
        val listed = manifest.audioHashes()
        for (a in audio.distinctBy { it.sha }) {
            if (a.sha !in listed) continue
            entry("audio/${a.sha}") { o ->
                val md = MessageDigest.getInstance("SHA-256")
                a.open().use { it.copyTo(DigestOutputStream(NonClosing(o), md), 64 * 1024) }
                if (with(BackupFormat) { md.digest().hex() } != a.sha) throw BackupException.Corrupt("audio_changed")
            }
        }
        entry("objects/$manifestSha") { it.write(manifestBytes) }
        zip.finish()
        zip.flush()
    }

    /**
     * Pass 1 ([objectsDir] null: verify only) and pass 2 (extract verified objects to [objectsDir], wanted audio to
     * [audioDir]). Any violation throws [BackupException] before anything is applied.
     */
    fun read(
        input: InputStream, objectsDir: File? = null, audioDir: File? = null, limits: ExtractLimits? = null,
        wantAudio: (String) -> Boolean = { false },
    ): Verified {
        val meter = limits?.let(::Meter)?.also { it.check() }
        val zin = ZipInputStream(BufferedInputStream(input, 64 * 1024))
        var head: Head? = null
        var manifestBytes: ByteArray? = null
        val objects = HashSet<String>()
        val audio = HashSet<String>()
        val objectSizes = HashMap<String, Long>()
        val audioSizes = HashMap<String, Long>()
        var count = 0
        while (true) {
            val e = try { zin.nextEntry } catch (ex: BackupException) { throw ex } catch (ex: Exception) { throw BackupException.Corrupt("zip") } ?: break
            if (++count > MAX_ENTRIES) throw BackupException.Corrupt("entries")
            val name = e.name
            if (e.isDirectory) throw BackupException.Corrupt("name")
            if (head == null) {
                if (name != HEAD) throw BackupException.NotABackup()
                val bytes = ByteArrayOutputStream().also { BackupFormat.copyCapped(zin, it, MAX_HEAD) }.toByteArray()
                head = runCatching { BackupFormat.json.decodeFromString(Head.serializer(), bytes.decodeToString()) }.getOrNull()
                    ?: throw BackupException.NotABackup()
                if (head.kind != BackupFormat.KIND) throw BackupException.NotABackup()
                if (head.minReaderFormat > BackupFormat.FORMAT) throw BackupException.NewerFormat()
                if (!BackupFormat.isHash(head.snapshot)) throw BackupException.Corrupt("head")
                continue
            }
            val obj = OBJECT.matchEntire(name)?.groupValues?.get(1)
            val aud = AUDIO.matchEntire(name)?.groupValues?.get(1)
            when {
                obj != null -> {
                    if (!objects.add(obj)) throw BackupException.Corrupt("duplicate")
                    val keep = obj == head.snapshot
                    val sink = if (keep) ByteArrayOutputStream() else null
                    val target = objectsDir?.takeIf { limits == null || obj in limits.objects }?.let { File(it, obj) }
                    objectSizes[obj] = copyHashed(zin, obj, if (obj == head.snapshot) minOf(MAX_OBJECT, 16L shl 20) else MAX_OBJECT, target, sink, meter)
                    if (keep) manifestBytes = sink!!.toByteArray()
                }
                aud != null -> {
                    if (!audio.add(aud)) throw BackupException.Corrupt("duplicate")
                    val target = audioDir?.takeIf { wantAudio(aud) }?.let { File(it, aud) }
                    audioSizes[aud] = copyHashed(zin, aud, MAX_AUDIO, target, null, meter)
                }
                else -> throw BackupException.Corrupt("name") // ../x, absolute paths, upper-case hashes, anything else
            }
        }
        // Read to the very end: with an encrypted file this authenticates every chunk, including the sealed last one
        // (a tail cut after the last ZIP entry would otherwise go unnoticed).
        try { val buf = ByteArray(64 * 1024); while (input.read(buf) >= 0) Unit } catch (e: java.io.IOException) { throw BackupException.Corrupt("zip") }
        val h = head ?: throw BackupException.NotABackup()
        val mBytes = manifestBytes ?: throw BackupException.Corrupt("no_manifest")
        val manifest = BackupFormat.parseManifest(mBytes.decodeToString())
        if (!objects.containsAll(manifest.objectHashes())) throw BackupException.Corrupt("missing_object")
        if (!audio.containsAll(manifest.audioHashes())) throw BackupException.Corrupt("missing_audio")
        return Verified(h, manifest, h.snapshot, objects, audio, objectSizes, audioSizes)
    }

    /** Copies one entry, counting (cap) and hashing; the file is kept only when the hash matches its name. */
    private fun copyHashed(input: InputStream, sha: String, cap: Long, target: File?, memory: ByteArrayOutputStream?, meter: Meter? = null): Long {
        val md = MessageDigest.getInstance("SHA-256")
        val tmp = target?.let { File(it.parentFile, it.name + ".part") }
        try {
            val sinks = mutableListOf<OutputStream>()
            tmp?.let { it.parentFile?.mkdirs(); sinks += it.outputStream().buffered(64 * 1024) }
            memory?.let { sinks += it }
            // Only bytes that land on disk count against the pass-2 budget.
            val metered = meter?.takeIf { tmp != null }
            val tee = object : OutputStream() {
                override fun write(b: Int) { metered?.add(1); md.update(b.toByte()); sinks.forEach { it.write(b) } }
                override fun write(b: ByteArray, off: Int, len: Int) { metered?.add(len); md.update(b, off, len); sinks.forEach { it.write(b, off, len) } }
            }
            val n = try { BackupFormat.copyCapped(input, tee, cap) } finally { sinks.filter { it !== memory }.forEach { it.close() } }
            if (with(BackupFormat) { md.digest().hex() } != sha) throw BackupException.Corrupt("hash_mismatch")
            if (tmp != null && target != null && !tmp.renameTo(target)) { target.delete(); if (!tmp.renameTo(target)) throw BackupException.Corrupt("io") }
            return n
        } catch (e: BackupException) {
            tmp?.delete(); throw e
        } catch (e: java.io.IOException) {
            tmp?.delete()
            if (tmp != null) meter?.check() // a full disk is NoSpace, not a damaged file
            throw BackupException.Corrupt("zip")
        }
    }

    private class NonClosing(private val o: OutputStream) : OutputStream() {
        override fun write(b: Int) = o.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = o.write(b, off, len)
        override fun close() {}
    }

    /** Opens a possibly encrypted backup: plain ZIP as is, `.enc` through [BackupCrypto] with [password]. */
    fun openPlain(raw: InputStream, password: (() -> CharArray?)): InputStream {
        val b = BufferedInputStream(raw, 64 * 1024)
        b.mark(BackupCrypto.MAGIC.size)
        val head = ByteArray(BackupCrypto.MAGIC.size)
        var got = 0
        while (got < head.size) { val r = b.read(head, got, head.size - got); if (r < 0) break; got += r }
        b.reset()
        if (!BackupCrypto.isEncrypted(head.copyOf(got))) return b
        val pw = password() ?: throw BackupException.WrongPassword()
        return BackupCrypto.decrypt(b, pw)
    }

    fun isEncrypted(raw: InputStream): Boolean = raw.use { s ->
        val head = ByteArray(BackupCrypto.MAGIC.size)
        var got = 0
        while (got < head.size) { val r = s.read(head, got, head.size - got); if (r < 0) break; got += r }
        BackupCrypto.isEncrypted(head.copyOf(got))
    }
}
