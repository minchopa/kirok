package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.AudioRef
import io.github.stopthinkingman.kirok.data.backup.BackupArchive
import io.github.stopthinkingman.kirok.data.backup.BackupCrypto
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreEngine
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** U-11: ZIP container round trip and every hostile shape. */
class BackupArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var stage: ObjectStaging
    private lateinit var manifest: SnapshotManifest
    private val audio = ByteArray(5000) { (it % 251).toByte() }
    private val audioSha = BackupFormat.sha256(audio)

    @Before
    fun setUp() {
        val db = BackupTestDb()
        recording(db, 1, sha = audioSha); recording(db, 2)
        BackupSamples.children(db, 1)
        stage = ObjectStaging(tmp.newFolder("stage"))
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(db, stage, { null }, emptyList(), false), null)
        val refs = units.map { u -> if (u.audio?.sha256 == audioSha) u.ref.copy(audio = AudioRef(audioSha, audio.size.toLong())) else u.ref }
        manifest = BackupSnapshots.manifest(refs, globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        db.close()
    }

    private fun archive(): ByteArray = ByteArrayOutputStream().also {
        BackupArchive.write(it, manifest, { sha -> stage.file(sha).inputStream() }, listOf(BackupArchive.AudioEntry(audioSha) { audio.inputStream() }))
    }.toByteArray()

    private fun rejected(bytes: ByteArray): BackupException? = runCatching { BackupArchive.read(ByteArrayInputStream(bytes)) }.exceptionOrNull() as? BackupException

    @Test
    fun roundTripRestoresTheSameRows() {
        val bytes = archive()
        val v = BackupArchive.read(ByteArrayInputStream(bytes))
        assertEquals(manifest, v.manifest)
        val objects = tmp.newFolder("objects"); val audioDir = tmp.newFolder("audio")
        BackupArchive.read(ByteArrayInputStream(bytes), objects, audioDir) { true }
        assertArrayEquals(audio, File(audioDir, audioSha).readBytes())
        val dst = BackupTestDb()
        val r = RestoreEngine(dst, { File(objects, it).takeIf(File::isFile)?.inputStream() }, tmp.newFolder()).apply(v.manifest, RestoreEngine.Options())
        assertEquals(2, r.inserted)
        assertEquals(1L, dst.count("SELECT COUNT(*) FROM highlights"))
        dst.close()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bos ->
        ZipOutputStream(bos).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }.toByteArray()

    private fun head(snapshot: String) = """{"kind":"kirok-backup","format":1,"min_reader_format":1,"snapshot":"$snapshot"}""".toByteArray()

    @Test
    fun hostileArchivesAreRejected() {
        val obj = "x".toByteArray(); val sha = BackupFormat.sha256(obj)
        for (name in listOf("../x", "objects/../../databases/kirok.db", "/abs/objects/$sha", "objects/${sha.uppercase()}", "objects/$sha/", "other.txt")) {
            assertTrue(name, rejected(zip(BackupArchive.HEAD to head(sha), name to obj)) != null)
        }
        // no manifest object (a file cut short)
        assertTrue(rejected(zip(BackupArchive.HEAD to head(sha))) is BackupException.Corrupt)
        // manifest.json not first / missing
        assertTrue(rejected(zip("objects/$sha" to obj, BackupArchive.HEAD to head(sha))) is BackupException.NotABackup)
        // hash mismatch
        assertTrue(rejected(zip(BackupArchive.HEAD to head(sha), "objects/$sha" to "y".toByteArray())) is BackupException.Corrupt)
        // decompressed size over the cap (zip bomb): 70 MB of zeros compresses to ~70 KB
        val bomb = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { z ->
                z.putNextEntry(ZipEntry(BackupArchive.HEAD)); z.write(head(sha)); z.closeEntry()
                z.putNextEntry(ZipEntry("objects/$sha")); val zero = ByteArray(1 shl 20); repeat(70) { z.write(zero) }; z.closeEntry()
            }
        }.toByteArray()
        assertTrue(bomb.size < 1_000_000)
        assertTrue(rejected(bomb) is BackupException.Corrupt)
        // a referenced object missing from the archive
        val good = archive()
        val cut = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { z ->
                java.util.zip.ZipInputStream(ByteArrayInputStream(good)).use { zin ->
                    var skipped = false
                    while (true) {
                        val e = zin.nextEntry ?: break
                        val data = zin.readBytes()
                        if (!skipped && e.name.startsWith("objects/") && e.name.removePrefix("objects/") == manifest.units.first().objectSha) { skipped = true; continue }
                        z.putNextEntry(ZipEntry(e.name)); z.write(data); z.closeEntry()
                    }
                }
            }
        }.toByteArray()
        assertTrue(rejected(cut) is BackupException.Corrupt)
        // garbage
        assertTrue(rejected("not a zip".toByteArray()) != null)
    }

    @Test
    fun encryptedArchiveRoundTripAndWrongPassword() {
        val k = BackupCrypto.newKey("correct horse".toCharArray(), iterations = 1_000)
        val enc = ByteArrayOutputStream().also { out -> BackupCrypto.encrypt(out, k).use { it.write(archive()) } }.toByteArray()
        assertTrue(BackupArchive.isEncrypted(ByteArrayInputStream(enc)))
        val v = BackupArchive.read(BackupArchive.openPlain(ByteArrayInputStream(enc)) { "correct horse".toCharArray() })
        assertEquals(manifest, v.manifest)
        val wrong = runCatching { BackupArchive.read(BackupArchive.openPlain(ByteArrayInputStream(enc)) { "wrong horse".toCharArray() }) }
        assertTrue(wrong.exceptionOrNull() is BackupException)
        // cut after the last ZIP entry but before the sealed last chunk: refused because the whole stream is read
        val truncated = enc.copyOf(enc.size - 10)
        assertTrue(runCatching { BackupArchive.read(BackupArchive.openPlain(ByteArrayInputStream(truncated)) { "correct horse".toCharArray() }) }.isFailure)
    }
}

/** U-12: chunked AEAD. */
class BackupCryptoTest {
    private val k = BackupCrypto.newKey("password-1".toCharArray(), iterations = 1_000)
    private val chunk = 1024

    private fun seal(data: ByteArray) = ByteArrayOutputStream().also { o -> BackupCrypto.encrypt(o, k, chunk).use { it.write(data) } }.toByteArray()
    private fun open(bytes: ByteArray, pw: String = "password-1") = BackupCrypto.decrypt(ByteArrayInputStream(bytes), pw.toCharArray()).readBytes()
    private val header = BackupCrypto.MAGIC.size + 16 + 4 + 4 + 8
    private val sealed = chunk + 16

    @Test
    fun roundTripAtEveryBoundary() {
        for (n in listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk, 3 * chunk + 7)) {
            val data = ByteArray(n) { (it * 31).toByte() }
            assertArrayEquals("n=$n", data, open(seal(data)))
        }
        // a stored key (enc_backup_key) still opens with the password
        assertArrayEquals(byteArrayOf(1, 2, 3), open(ByteArrayOutputStream().also { o ->
            BackupCrypto.encrypt(o, BackupCrypto.Keyed.decode(k.encode())!!, chunk).use { it.write(byteArrayOf(1, 2, 3)) }
        }.toByteArray()))
    }

    private fun fails(bytes: ByteArray, pw: String = "password-1") = runCatching { open(bytes, pw) }.isFailure

    @Test
    fun tamperingFails() {
        val data = ByteArray(3 * chunk + 100) { it.toByte() }
        val enc = seal(data)
        assertTrue("wrong password", fails(enc, "password-2"))
        for (bit in listOf(header + 5, header + sealed + 3, enc.size - 1, 12)) {
            val t = enc.copyOf(); t[bit] = (t[bit].toInt() xor 1).toByte()
            assertTrue("bit $bit", fails(t))
        }
        // drop the last chunk (truncation at a chunk boundary)
        assertTrue("truncated", fails(enc.copyOf(header + 3 * sealed)))
        // swap chunk 0 and 1
        val swapped = enc.copyOf()
        System.arraycopy(enc, header + sealed, swapped, header, sealed)
        System.arraycopy(enc, header, swapped, header + sealed, sealed)
        assertTrue("reordered", fails(swapped))
        // duplicate chunk 0 in place of chunk 1
        val dup = enc.copyOf(); System.arraycopy(enc, header, dup, header + sealed, sealed)
        assertTrue("duplicated", fails(dup))
        // empty after header
        assertTrue(fails(enc.copyOf(header)))
    }
}

/** U-13: newer formats are refused before any write; unknown fields are ignored. */
class BackupFormatTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun newerFormatRefusedUnknownFieldsIgnored() {
        val newer = """{"kind":"kirok-backup","format":2,"min_reader_format":2,"snapshot_id":"20261216T091530Z-3f9a12cd","units":[]}"""
        assertTrue(runCatching { BackupFormat.parseManifest(newer) }.exceptionOrNull() is BackupException.NewerFormat)
        assertTrue(runCatching { BackupFormat.parseManifest("""{"kind":"other","format":1}""") }.exceptionOrNull() is BackupException.NotABackup)
        val db = BackupTestDb()
        val m = SnapshotManifest(format = 2, minReaderFormat = 2, snapshotId = "20261216T091530Z-3f9a12cd")
        val r = runCatching { RestoreEngine(db, { null }, tmp.newFolder()).apply(m, RestoreEngine.Options()) }
        assertTrue(r.exceptionOrNull() is BackupException.NewerFormat)
        assertEquals(0L, db.count("SELECT COUNT(*) FROM backup_meta WHERE key LIKE 'restore_%'"))
        val fine = """{"kind":"kirok-backup","format":1,"min_reader_format":1,"future_field":{"a":1},"snapshot_id":"20261216T091530Z-3f9a12cd",
            "units":[{"key":"k","object":"${"a".repeat(64)}","bytes":1,"new_thing":true}],"globals":{"new_slot":"x"}}"""
        assertEquals(1, BackupFormat.parseManifest(fine).units.size)
        // a format-1 unit with unknown fields restores
        val src = BackupTestDb(); recording(src, 1)
        val stage = ObjectStaging(tmp.newFolder())
        val (units, globals) = BackupSnapshots.exportAll(BackupExporter(src, stage, { null }, emptyList(), false), null)
        val text = BackupFormat.gunzip(stage.file(units.single().ref.objectSha).inputStream())
        val extended = text.replaceFirst("{", """{"from_the_future":[1,2],""").replace("\"userNote\"", "\"brandNewColumn\":5,\"userNote\"")
        val (sha, bytes) = stage.put(BackupFormat.gzip(extended))
        val mf = BackupSnapshots.manifest(listOf(units.single().ref.copy(objectSha = sha, bytes = bytes)), globals, DeviceInfo("0".repeat(32)), 1_765_000_000_000, ByteArray(4))
        val res = RestoreEngine(db, { stage.file(it).inputStream() }, tmp.newFolder()).apply(mf, RestoreEngine.Options())
        assertEquals(1, res.inserted)
        db.close(); src.close()
    }
}
