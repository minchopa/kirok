package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.backup.DriveBackup
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.data.library.DriveReadable
import io.github.stopthinkingman.kirok.data.library.FolderDocs
import io.github.stopthinkingman.kirok.data.library.FolderReadable
import io.github.stopthinkingman.kirok.data.library.LibraryScan
import io.github.stopthinkingman.kirok.data.library.ReadableNames
import io.github.stopthinkingman.kirok.data.library.ReadableRunner
import io.github.stopthinkingman.kirok.data.library.ReadableSet
import io.github.stopthinkingman.kirok.data.library.ReadableStore
import io.github.stopthinkingman.kirok.data.library.ReadableSync
import io.github.stopthinkingman.kirok.data.library.ReadableZip
import io.github.stopthinkingman.kirok.data.library.ViewerFiles
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.DriveStore
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import io.github.stopthinkingman.kirok.network.gdrive.UploadStatus
import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class ReadableStorageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val db = BackupTestDb()
    private val viewer = ViewerFiles("<html><body><div id=\"app\"></div></body></html>", "1", "a{}")
    private var now = 1_800_000_000_000L
    private val none = emptySet<Long>()

    @After fun close() = db.close()

    private fun sha(id: Long) = Hashing.sha256Hex("$id")
    private fun rec(id: Long, note: String? = null) = BackupSamples.recording(db, id, sha = sha(id), note = note)

    private suspend fun plan(excluded: Set<Long> = none, trashed: Set<Long> = none, v: ViewerFiles = viewer, goesOn: suspend () -> Boolean = { true }) =
        ReadableSet(LibraryScan(db, DocSamples.DEVICE, excluded, trashed), v, File(tmp.root, "lib/readable.json")) { now }.plan(goesOn)

    private class Mem : ReadableStore {
        val files = linkedMapOf<String, ByteArray>()
        val log = mutableListOf<String>()
        var limit = Long.MAX_VALUE
        var fail: (String) -> Exception? = { null }
        override suspend fun list() = files.mapValues { ReadableSet.sha(it.value) }
        override suspend fun put(name: String, bytes: ByteArray, sha: String) { fail(name)?.let { throw it }; log += "+$name"; files[name] = bytes }
        override suspend fun delete(name: String) { log += "-$name"; files.remove(name) }
        override suspend fun allowed(bytes: Long) = bytes <= limit
        override fun refused(e: Exception) = e is IllegalStateException
        fun text() = files.entries.joinToString { it.key + it.value.decodeToString() }
    }

    @Test fun onlyWhatChangedIsSentAndTheListGoesLast() = runBlocking {
        (1L..3L).forEach { rec(it) }
        val s = Mem()
        assertEquals(ReadableSync.Result(sent = 7), ReadableSync.run(plan()!!, s))
        assertEquals("+index.html", s.log.last())
        now += 60_000
        s.log.clear()
        assertEquals("nothing changed, the list neither", ReadableSync.Result(), ReadableSync.run(plan()!!, s))
        db.exec("UPDATE recordings SET userNote = '새 메모' WHERE id = 2")
        assertEquals(ReadableSync.Result(sent = 2), ReadableSync.run(plan()!!, s))
        assertTrue(s.log.none { "제목 1" in it || "제목 3" in it } && s.text().contains("새 메모"))
        // Another title is another name.
        s.log.clear()
        db.exec("UPDATE recordings SET title = '다른 제목' WHERE id = 2")
        assertEquals(ReadableSync.Result(sent = 3, deleted = 2), ReadableSync.run(plan()!!, s))
        assertFalse(s.text().contains("제목 2"))
        // A to-do is checked in a table of its own; another viewer makes every page again, but no .md.
        BackupSamples.children(db, 1)
        db.exec("UPDATE summaries SET todoStateJson = '[]' WHERE recordingId = 1")
        ReadableSync.run(plan()!!, s)
        s.log.clear()
        ReadableSync.run(plan(v = ViewerFiles("<html><body></body></html>", "2", ""))!!, s)
        assertEquals(4, s.log.size)
        assertTrue(s.log.none { it.endsWith(".md") })
    }

    @Test fun whatIsExcludedDeletedOrInTheTrashGoesAway() = runBlocking {
        (1L..4L).forEach { rec(it, note = "비밀$it") }
        val s = Mem()
        ReadableSync.run(plan()!!, s)
        db.exec("UPDATE recordings SET deletedAtMs = 5 WHERE id IN (2, 3)")
        // 2: deleted on the web. 3: just now on the phone, may still be undone.
        ReadableSync.run(plan(excluded = setOf(1), trashed = setOf(2))!!, s)
        assertEquals(listOf(false, false, true, true), (1..4).map { "비밀$it" in s.text() })
        assertFalse("제목 1" in s.files.getValue(ReadableNames.INDEX).decodeToString())
        db.exec("UPDATE recordings SET state = 'SKIPPED', stateReason = '삭제됨', title = NULL, transcriptText = NULL, transcriptJson = NULL WHERE id = 3")
        ReadableSync.run(plan(excluded = setOf(1, 4), trashed = setOf(2))!!, s)
        assertEquals("nothing left, not even the list", emptySet<String>(), s.files.keys)
    }

    @Test fun aRecordingBeingTranscribedAgainKeepsItsFiles() = runBlocking {
        rec(1)
        val s = Mem()
        ReadableSync.run(plan()!!, s)
        db.exec("UPDATE recordings SET state = 'TRANSCRIBING', transcriptText = NULL, transcriptJson = NULL WHERE id = 1")
        assertEquals(ReadableSync.Result(), ReadableSync.run(plan()!!, s))
        assertEquals(3, s.files.size)
    }

    @Test fun stopsAndGoesOn() = runBlocking {
        (1L..4L).forEach { rec(it) }
        val s = Mem()
        var n = 0
        assertNull(plan { ++n < 3 })
        val p = plan()!!
        n = 0
        assertTrue(ReadableSync.run(p, s) { ++n < 4 }.left)
        assertEquals(3, s.files.size)
        s.limit = 10
        assertTrue(ReadableSync.run(p, s).held)
        s.limit = Long.MAX_VALUE
        s.fail = { if (s.files.size == 5) WifiOnlyHoldException() else null }
        assertEquals(ReadableSync.Result(sent = 2, held = true), ReadableSync.run(p, s))
        // One that is refused does not keep the others away.
        s.fail = { if (it.endsWith("[${sha(1).take(8)}].md")) IllegalStateException() else null }
        ReadableSync.run(p, s)
        s.fail = { null }
        ReadableSync.run(p, s)
        assertEquals(9, s.files.size)
        assertEquals(9, ReadableSync.clear(s))
    }

    @Test fun aZipHoldsThemAll() = runBlocking {
        (1L..2L).forEach { rec(it) }
        rec(3, note = "제외")
        val out = ByteArrayOutputStream()
        assertEquals(2, ReadableZip.write(plan(excluded = setOf(3))!!, out))
        val names = ZipInputStream(out.toByteArray().inputStream()).use { z -> generateSequence { z.nextEntry }.map { it.name }.toList() }
        assertEquals(5, names.size)
        assertTrue(names.all { it.startsWith("Kirok 읽기용/") } && names.last().endsWith("/index.html"))
        assertFalse("제외" in out.toString())
    }

    @Test fun withABackupPasswordTheyHaveToBeAskedFor() {
        val plain = AppSettings()
        assertTrue(plain.readablePcOn && plain.readableDriveOn && plain.readableFolderOn)
        val locked = plain.copy(backupKeyStored = true)
        assertTrue(locked.readablePcOn)
        assertFalse(locked.readableDriveOn || locked.readableFolderOn)
        assertTrue(locked.copy(readableDrive = true).readableDriveOn)
    }

    // ---- Google Drive

    private class Drive : DriveStore {
        val files = linkedMapOf<String, Pair<DriveFile, ByteArray>>()
        private val sessions = HashMap<String, Pair<String?, UploadMeta>>()
        private var n = 0
        fun add(f: DriveFile, b: ByteArray = ByteArray(0)) { files[f.id] = f to b }
        override suspend fun tokenState() = TokenResult.Ok("FAKE")
        override suspend fun account() = "FAKE"
        // As Drive: every condition has to hold.
        override suspend fun list(q: String, space: String) = Regex("key='(\\w+)' and value='([^']*)'").findAll(q).map { it.groupValues[1] to it.groupValues[2] }.toList()
            .let { c -> files.values.map { it.first }.filter { f -> !f.trashed && c.all { f.appProperties[it.first] == it.second } } }
        override suspend fun getFile(id: String) = files[id]?.first
        override suspend fun createFolder(name: String, parent: String?, props: Map<String, String>) = "d${++n}".also { add(DriveFile(it, name, parents = listOfNotNull(parent), appProperties = props)) }
        override suspend fun startUpload(meta: UploadMeta, size: Long) = "s${++n}".also { sessions[it] = null to meta }
        override suspend fun startUpdate(id: String, meta: UploadMeta, size: Long): String {
            if (id !in files) throw DriveException.Api(404, null)
            assertNull(meta.parents)
            return "s${++n}".also { sessions[it] = id to meta }
        }
        override suspend fun uploadFrom(sessionUri: String, file: File, offset: Long, deadlineMs: Long, canContinue: suspend () -> Boolean): UploadOutcome {
            val (old, m) = sessions.getValue(sessionUri)
            val id = old ?: "f${++n}"
            add(DriveFile(id, m.name, parents = m.parents ?: files.getValue(id).first.parents, appProperties = m.appProperties), file.readBytes())
            return UploadOutcome.Done(id, file.length())
        }
        override suspend fun uploadStatus(sessionUri: String, size: Long) = UploadStatus.Expired
        override suspend fun download(id: String, dest: File, have: Long) = 0L
        override suspend fun delete(id: String) { files.remove(id) }
    }

    private fun readable(d: Drive, device: String = DocSamples.DEVICE) =
        DriveReadable(d, device, "FAKE 기기", File(tmp.root, "up/part"), { DriveBackup.liveRoot(d, null) })

    @Test fun onDriveOnlyFilesWithOurMarkAreTouched() = runBlocking {
        (1L..2L).forEach { rec(it) }
        val d = Drive()
        val other = "f".repeat(32)
        ReadableSync.run(plan()!!, readable(d))
        val folder = d.files.values.single { it.first.name == "읽기용" }.first
        assertEquals(listOf("Kirok 백업"), folder.parents.map { d.files.getValue(it).first.name })
        val mine = d.files.values.filter { folder.id in it.first.parents }.associate { it.first.name to it.first.id }
        assertEquals(5, mine.size)
        // The user's own file, a backup, the files of another phone: also with a name of ours.
        d.add(DriveFile("user", "index.html", parents = listOf(folder.id)))
        d.add(DriveFile("archive", "a.kirokbackup", parents = folder.parents, appProperties = mapOf("kirokKind" to "archive", "device" to DocSamples.DEVICE)))
        d.add(DriveFile("theirs", "index.html", parents = listOf(folder.id), appProperties = mapOf("kirokKind" to "readable", "device" to other, "sha" to "1")))
        // Sent twice after a lost answer.
        d.add(d.files.getValue(mine.getValue("index.html")).first.copy(id = "twice"))
        db.exec("UPDATE recordings SET userNote = '바뀜' WHERE id = 1")
        assertEquals(2, ReadableSync.run(plan()!!, readable(d)).sent)
        assertEquals("a changed file stays the same file", mine.values.toSet(), d.files.keys.intersect(mine.values.toSet()))
        assertFalse("twice" in d.files)
        assertTrue(d.files.values.any { "바뀜" in it.second.decodeToString() })
        // Another phone has a folder of its own.
        ReadableSync.run(plan()!!, readable(d, other))
        assertEquals(setOf("읽기용", "읽기용 (FAKE 기기)"), d.files.values.filter { it.first.appProperties["kirokKind"] == "readable-root" }.map { it.first.name }.toSet())
        assertEquals(5, ReadableSync.clear(readable(d)))
        assertTrue(listOf("user", "archive", "theirs").all { it in d.files })
        // The folder is in the bin: a new one, everything again.
        ReadableSync.run(plan()!!, readable(d))
        d.add(folder.copy(trashed = true))
        assertEquals(5, ReadableSync.run(plan()!!, readable(d)).sent)
    }

    @Test fun whateverFailsHereTheBackupStaysDone() {
        for (e in listOf(java.io.IOException("FAKE"), DriveException.QuotaFull(), IllegalStateException(), OutOfMemoryError()))
            assertEquals(ReadableRunner.Outcome.FAILED, ReadableRunner.guarded { throw e })
        assertTrue("a stopped worker stops", runCatching { ReadableRunner.guarded { throw kotlinx.coroutines.CancellationException() } }.isFailure)
        // The backup is noted as done before these files are touched.
        val worker = File("src/main/java/io/github/stopthinkingman/kirok/worker/BackupWorker.kt").readText()
        assertTrue(worker.indexOf("is PcBackup.Outcome.Done") in 0 until worker.indexOf("g.readable.run("))
    }

    /** A real folder whose ids are the paths, as on the internal storage, or numbers that go with the file. */
    private class Folder(val root: File, val paths: Boolean) : FolderDocs {
        val ids = HashMap<String, String>()
        private var n = 0
        var cut: Int? = null
        private fun id(f: File) = if (paths) f.path else ids.getOrPut(f.path) { "${++n}" }
        private fun file(id: String) = if (paths) File(id) else File(ids.entries.first { it.value == id }.key)
        override fun children(dir: String?) = (dir?.let(::file) ?: root).listFiles()!!.associate { it.name to id(it) }
        override fun createDir(name: String) = File(root, name).also { check(it.mkdir()) }.let(::id)
        override fun create(dir: String, name: String) = File(file(dir), name).also { check(it.createNewFile()) }.let(::id)
        override fun read(id: String) = file(id).inputStream()
        override fun write(id: String, bytes: ByteArray) {
            cut?.let { cut = null; file(id).writeBytes(bytes.copyOf(it)); throw java.io.IOException("cut") }
            file(id).writeBytes(bytes)
        }
        override fun delete(id: String) { file(id).delete() }
        /** The user puts another file there. */
        fun replace(f: File, text: String) { f.writeText(text); if (!paths) ids.remove(f.path) }
    }

    @Test fun aFileOfTheUserInTheFolderIsNeverChanged() = runBlocking {
        for (paths in listOf(true, false)) {
            val root = tmp.newFolder("picked$paths")
            val dir = File(root, ReadableZip.DIR).apply { mkdir() }
            val docs = Folder(root, paths)
            val state = File(tmp.root, "$paths/folder.json")
            fun store() = FolderReadable(docs, "tree", state)
            rec(1); rec(2)
            // There before the first time.
            val index = File(dir, "index.html").apply { writeText("내 파일") }
            assertEquals(ReadableSync.Result(sent = 4, failed = 1), ReadableSync.run(plan()!!, store()))
            assertEquals(ReadableSync.Result(failed = 1), ReadableSync.run(plan()!!, store()))
            assertEquals("내 파일", index.readText())
            // Out of the way: written, and written again when it changes.
            index.delete(); docs.ids.remove(index.path)
            assertEquals(ReadableSync.Result(sent = 1), ReadableSync.run(plan()!!, store()))
            db.exec("UPDATE recordings SET userNote = 'a$paths' WHERE id = 1")
            assertEquals(2, ReadableSync.run(plan()!!, store()).sent)
            // Replaced afterwards, one of a recording that changes and one of a recording that goes.
            val one = dir.listFiles()!!.first { "제목 1" in it.name && it.name.endsWith(".md") }
            val two = dir.listFiles()!!.first { "제목 2" in it.name && it.name.endsWith(".md") }
            docs.replace(one, "바꾼 하나"); docs.replace(two, "바꾼 둘"); docs.replace(index, "바꾼 목록")
            db.exec("UPDATE recordings SET userNote = 'b$paths' WHERE id = 1")
            val r = ReadableSync.run(plan(excluded = setOf(2))!!, store())
            assertEquals(1 to 2, r.sent to r.failed)
            assertFalse(File(dir, two.name.replace(".md", ".html")).exists())
            ReadableSync.clear(store())
            assertEquals(listOf("바꾼 하나", "바꾼 둘", "바꾼 목록"), listOf(one, two, index).map { it.readText() })
            assertEquals("only those", 3, dir.listFiles()!!.size)
            db.exec("DELETE FROM recordings")
        }
    }

    @Test fun aFileCutShortIsWrittenAgainButNotOneThatTookItsPlace() = runBlocking {
        val root = tmp.newFolder("picked")
        val docs = Folder(root, true)
        fun store() = FolderReadable(docs, "tree", File(tmp.root, "x/folder.json"))
        rec(1)
        for (bytes in listOf(0, 10)) {
            docs.cut = bytes
            assertTrue(runCatching { ReadableSync.run(plan()!!, store()) }.isFailure)
            assertEquals(3 to 0, ReadableSync.run(plan()!!, store()).let { it.sent to it.failed })
            ReadableSync.clear(store())
            assertEquals(0, File(root, ReadableZip.DIR).listFiles()!!.size)
        }
        docs.cut = 10
        assertTrue(runCatching { ReadableSync.run(plan()!!, store()) }.isFailure)
        val f = File(root, ReadableZip.DIR).listFiles()!!.single().apply { writeText("내 파일") }
        assertEquals(2 to 1, ReadableSync.run(plan()!!, store()).let { it.sent to it.failed })
        ReadableSync.clear(store())
        assertEquals("내 파일", f.readText())
    }
}
