package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.AudioRef
import io.github.stopthinkingman.kirok.data.backup.BackupArchive
import io.github.stopthinkingman.kirok.data.backup.BackupCrypto
import io.github.stopthinkingman.kirok.data.backup.BackupEncryption
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.RestoreStaging
import io.github.stopthinkingman.kirok.data.backup.SnapshotManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

/** v0.4.1 red-team fixes: hostile snapshot ids (P0), encryption intent (P1), restore storage exhaustion (P1). */
class BackupRedTeamTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var stage: ObjectStaging
    private lateinit var manifest: SnapshotManifest
    private val audio = ByteArray(5000) { (it % 251).toByte() }
    private val audioSha = BackupFormat.sha256(audio)

    /** App data the restore must never touch: siblings and parents of the restore root, and pending restore audio. */
    private lateinit var filesDir: File
    private lateinit var restoreRoot: File
    private lateinit var audioDest: File
    private lateinit var sentinels: List<File>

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

        filesDir = tmp.newFolder("files")
        restoreRoot = File(filesDir, "restore").apply { mkdirs() }
        audioDest = File(restoreRoot, "audio").apply { mkdirs() }
        sentinels = listOf(
            File(filesDir, "attachments/1/p.jpg"), File(filesDir, "datastore/settings.preferences_pb"), File(filesDir, "top.db"),
            File(restoreRoot, "keep.txt"), File(audioDest, "pending-audio"), File(tmp.root, "outside.txt"),
        ).onEach { it.parentFile.mkdirs(); it.writeText("keep") }
    }

    private fun archive(m: SnapshotManifest = manifest, extra: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        if (extra.isEmpty()) return ByteArrayOutputStream().also {
            BackupArchive.write(it, m, { sha -> stage.file(sha).inputStream() }, listOf(BackupArchive.AudioEntry(audioSha) { audio.inputStream() }))
        }.toByteArray()
        // Hand-built: head, every object, the extra entries, the manifest last.
        val mBytes = BackupFormat.json.encodeToString(SnapshotManifest.serializer(), m).toByteArray()
        val mSha = BackupFormat.sha256(mBytes)
        return ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { z ->
                fun put(n: String, b: ByteArray) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
                put(BackupArchive.HEAD, """{"kind":"kirok-backup","format":1,"min_reader_format":1,"snapshot":"$mSha"}""".toByteArray())
                m.objectHashes().sorted().forEach { put("objects/$it", stage.file(it).readBytes()) }
                put("audio/$audioSha", audio)
                extra.forEach { (n, b) -> put(n, b) }
                put("objects/$mSha", mBytes)
            }
        }.toByteArray()
    }

    private fun staging(free: () -> Long = { Long.MAX_VALUE / 4 }, reserve: Long = 0, checkEvery: Long = 4L shl 20) =
        RestoreStaging(restoreRoot, free, reserve, checkEvery)

    private fun assertNothingTouched() {
        sentinels.forEach { assertTrue("${it.path} survived", it.isFile && it.readText() == "keep") }
        val left = restoreRoot.listFiles()!!.map { it.name }.toSet()
        assertEquals("no staging left behind", setOf("keep.txt", "audio"), left)
        assertEquals(setOf("pending-audio"), audioDest.list()!!.toSet())
    }

    // ---- P0: a manifest snapshot_id never names a path

    @Test
    fun hostileSnapshotIdsAreRejectedAndDeleteNothing() {
        for (id in listOf("", "..", "../foo", "a/b", "../../files", "/", "20261216T091530Z-3f9a12cd/..", "20261216T091530Z-3F9A12CD")) {
            val bytes = archive(manifest.copy(snapshotId = id))
            val e = runCatching { staging().stageArchive({ ByteArrayInputStream(bytes) }, true, audioDest) }.exceptionOrNull()
            assertTrue("id '$id' → Corrupt, got $e", e is BackupException.Corrupt)
            val json = BackupFormat.json.encodeToString(SnapshotManifest.serializer(), manifest.copy(snapshotId = id))
            assertTrue(runCatching { BackupFormat.parseManifest(json) }.exceptionOrNull() is BackupException.Corrupt)
            assertNothingTouched()
        }
        // A missing snapshot_id (defaults to "") is refused the same way.
        val noId = """{"kind":"kirok-backup","format":1,"units":[]}"""
        assertTrue(runCatching { BackupFormat.parseManifest(noId) }.exceptionOrNull() is BackupException.Corrupt)
        // The newer-format rule still wins over the id check.
        val newer = """{"kind":"kirok-backup","format":2,"min_reader_format":2,"snapshot_id":"..","units":[]}"""
        assertTrue(runCatching { BackupFormat.parseManifest(newer) }.exceptionOrNull() is BackupException.NewerFormat)
    }

    @Test
    fun validArchiveStagesInAnAppNamedDirMarkedWithItsId() {
        // A leftover directory named like the snapshot (older app version) is not replaced or deleted by staging.
        val legacy = File(restoreRoot, manifest.snapshotId).apply { mkdirs(); File(this, "x").writeText("old") }
        val x = staging().stageArchive({ ByteArrayInputStream(archive()) }, true, audioDest)
        assertTrue(x.dir.name.startsWith(RestoreStaging.PREFIX))
        assertEquals(restoreRoot.canonicalPath, x.dir.parentFile.canonicalPath)
        assertEquals(manifest, x.manifest)
        assertEquals(manifest.snapshotId, staging().snapshotOf(x.dir))
        assertArrayEquals(audio, File(audioDest, audioSha).readBytes())
        assertEquals(setOf(audioSha), x.audio)
        assertTrue(File(legacy, "x").isFile)
        // Crash recovery reads the marker; a tampered marker is ignored; legacy dirs fall back to their name.
        File(x.dir, RestoreStaging.MARKER).writeText("../..")
        assertNull(staging().snapshotOf(x.dir))
        assertEquals(manifest.snapshotId, staging().snapshotOf(legacy))
        assertNull(staging().snapshotOf(File(restoreRoot, "incoming-unmarked").apply { mkdirs() }))
    }

    // ---- P1: encryption intent never falls back to plaintext

    @Test
    fun lostKeyWithEncryptionIntentWritesNothing() {
        // Folder: a key was stored but the Keystore could not decrypt it ("") or it is garbage.
        assertTrue(runCatching { BackupEncryption.folderKey(true, "") }.exceptionOrNull() is BackupException.KeyLost)
        assertTrue(runCatching { BackupEncryption.folderKey(true, "not-base64!") }.exceptionOrNull() is BackupException.KeyLost)
        assertNull(BackupEncryption.folderKey(false, "")) // the user chose no password
        val k = BackupCrypto.newKey("correct horse".toCharArray(), iterations = 1000)
        assertArrayEquals(k.key, BackupEncryption.folderKey(true, k.encode())!!.key)

        // File: the screen was re-created while the picker was open (intent kept, key gone) → 0 bytes written.
        val out = ByteArrayOutputStream()
        assertTrue(runCatching { BackupEncryption.sink(out, encrypt = true, key = null) }.exceptionOrNull() is BackupException.KeyLost)
        assertEquals(0, out.size())
        assertNull(BackupEncryption.fileKey(false, null))

        // With the key the stream is encrypted (magic header), never the plain ZIP.
        val enc = ByteArrayOutputStream()
        BackupEncryption.sink(enc, true, k).use { s -> BackupArchive.write(s, manifest, { stage.file(it).inputStream() }, emptyList()) }
        assertTrue(BackupCrypto.isEncrypted(enc.toByteArray().copyOf(BackupCrypto.MAGIC.size)))
        assertFalse(enc.toByteArray().copyOf(2).contentEquals(byteArrayOf('P'.code.toByte(), 'K'.code.toByte())))
    }

    // ---- P1: restore extracts only what the manifest references, within budget and free space

    @Test
    fun unreferencedEntriesAreVerifiedButNeverExtracted() {
        val junk = ByteArray(200_000) { (it * 31).toByte() }
        val junkSha = BackupFormat.sha256(junk)
        val junkAudio = ByteArray(300_000) { 3 }
        val junkAudioSha = BackupFormat.sha256(junkAudio)
        val bytes = archive(extra = listOf("objects/$junkSha" to junk, "audio/$junkAudioSha" to junkAudio))
        val x = staging().stageArchive({ ByteArrayInputStream(bytes) }, true, audioDest)
        assertFalse(File(x.objects, junkSha).exists())
        assertFalse(File(audioDest, junkAudioSha).exists())
        assertEquals(manifest.objectHashes() + BackupFormat.sha256(BackupFormat.json.encodeToString(SnapshotManifest.serializer(), manifest).toByteArray()),
            x.objects.list()!!.toSet())
        // Not wanted → no audio at all.
        File(audioDest, audioSha).delete()
        val y = staging().stageArchive({ ByteArrayInputStream(bytes) }, false, audioDest)
        assertTrue(y.audio.isEmpty())
        assertFalse(File(audioDest, audioSha).exists())
    }

    @Test
    fun notEnoughFreeSpaceStopsBeforeExtracting() {
        val e = runCatching { staging(free = { 10_000 }, reserve = 8_000).stageArchive({ ByteArrayInputStream(archive()) }, true, audioDest) }.exceptionOrNull()
        assertTrue("got $e", e is BackupException.NoSpace)
        assertNothingTouched()
    }

    @Test
    fun freeSpaceDroppingDuringExtractionStopsAndCleansUp() {
        var calls = 0
        var droppedAfterWrite = false
        // Plenty at the pre-check and at the start of pass 2, then the disk fills up while pass 2 is writing.
        val free = {
            if (calls++ >= 2) { droppedAfterWrite = restoreRoot.walk().any { it.isFile && it.parentFile.name == "objects" }; 0L } else Long.MAX_VALUE / 4
        }
        val e = runCatching {
            staging(free = free, reserve = 1, checkEvery = 1).stageArchive({ ByteArrayInputStream(archive()) }, true, audioDest)
        }.exceptionOrNull()
        assertTrue("got $e", e is BackupException.NoSpace)
        assertTrue("stopped mid-extraction, after the first files were written", droppedAfterWrite)
        assertNothingTouched()
    }

    @Test
    fun encryptedArchiveStagesWithOnePasswordReadTwice() {
        val pw = "correct horse".toCharArray()
        val k = BackupCrypto.newKey(pw, iterations = 1000)
        val enc = ByteArrayOutputStream().also { o ->
            BackupCrypto.encrypt(o, k).use { s -> BackupArchive.write(s, manifest, { stage.file(it).inputStream() }, listOf(BackupArchive.AudioEntry(audioSha) { audio.inputStream() })) }
        }.toByteArray()
        val x = staging().stageArchive({ BackupArchive.openPlain(ByteArrayInputStream(enc)) { pw } }, true, audioDest)
        assertEquals(manifest, x.manifest)
        assertArrayEquals("password intact after both passes", "correct horse".toCharArray(), pw)
        x.dir.deleteRecursively(); File(audioDest, audioSha).delete()
        val wrong = "wrong horse!".toCharArray()
        val e = runCatching { staging().stageArchive({ BackupArchive.openPlain(ByteArrayInputStream(enc)) { wrong } }, true, audioDest) }.exceptionOrNull()
        assertTrue("got $e", e is BackupException.WrongPassword)
        assertNothingTouched()
    }

    @Test
    fun cumulativeExtractionCapIsEnforced() {
        val out = tmp.newFolder("out"); val aud = tmp.newFolder("aud")
        val limits = BackupArchive.ExtractLimits(manifest.objectHashes(), maxBytes = 100, reserveBytes = 0, freeSpace = { Long.MAX_VALUE })
        val e = runCatching { BackupArchive.read(ByteArrayInputStream(archive()), out, aud, limits) { true } }.exceptionOrNull()
        assertTrue("got $e", e is BackupException.NoSpace)
        assertTrue("no partial files", out.walk().none { it.isFile && it.length() > 100 })
    }

    @Test
    fun aSecondPassWithDifferentBytesIsRefused() {
        val a = archive()
        val other = manifest.copy(snapshotId = "20261216T091530Z-00000001")
        val b = archive(other)
        var n = 0
        val e = runCatching { staging().stageArchive({ ByteArrayInputStream(if (n++ == 0) a else b) }, true, audioDest) }.exceptionOrNull()
        assertTrue("got $e", e is BackupException)
        assertNothingTouched()
    }
}
