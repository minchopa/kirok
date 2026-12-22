package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.BackupSamples.recording
import io.github.stopthinkingman.kirok.data.backup.BackupException
import io.github.stopthinkingman.kirok.data.backup.BackupExporter
import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.backup.BackupSnapshots
import io.github.stopthinkingman.kirok.data.backup.BackupSql
import io.github.stopthinkingman.kirok.data.backup.DeviceInfo
import io.github.stopthinkingman.kirok.data.backup.ObjectStaging
import io.github.stopthinkingman.kirok.data.backup.PcBackup
import io.github.stopthinkingman.kirok.data.backup.SqlRow
import io.github.stopthinkingman.kirok.network.bridge.BackupClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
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
import java.io.File
import java.util.Collections

/** The Go bridge answers `Expect: 100-continue` itself; MockWebServer only does with this socket policy. */
abstract class ContinueDispatcher : Dispatcher() {
    override fun peek(): MockResponse = MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.EXPECT_CONTINUE)
}

/** U-14: streaming PUTs, the Wi-Fi-only gate (0 requests) and the per-file audio gate, against a fake bridge. */
class BackupClientTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val stored = Collections.synchronizedSet(mutableSetOf<String>())
    private var commits = 0
    /** Commit bodies received (manifest JSON). */
    private val manifests = Collections.synchronizedList(mutableListOf<String>())
    /** Audio the fake bridge claims to have lost on the next commit (409 missing_objects with missing_audio). */
    private var loseAudioOnce: String? = null
    private val checkSizes = Collections.synchronizedList(mutableListOf<Int>())
    private val checkBodies = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        server.dispatcher = object : ContinueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/v1/backups/objects/check" -> {
                        val text = request.body.readUtf8()
                        checkBodies += text
                        val o = Json.parseToJsonElement(text).jsonObject
                        checkSizes += o["objects"]!!.jsonArray.size
                        fun miss(k: String) = o[k]!!.jsonArray.map { it.jsonPrimitive.content }.filter { it !in stored }
                        MockResponse().setBody("""{"missing_objects":${miss("objects").joinToString(",", "[", "]") { "\"$it\"" }},"missing_audio":${miss("audio").joinToString(",", "[", "]") { "\"$it\"" }}}""")
                    }
                    request.method == "PUT" && (path.startsWith("/v1/backups/objects/") || path.startsWith("/v1/backups/audio/")) -> {
                        val sha = path.substringAfterLast('/')
                        val body = request.body.readByteArray()
                        if (BackupFormat.sha256(body) != sha) MockResponse().setResponseCode(422).setBody("""{"error_code":"hash_mismatch"}""")
                        else { stored += sha; MockResponse().setResponseCode(201).setBody("""{"status":"created"}""") }
                    }
                    request.method == "PUT" && path.contains("/snapshots/") -> {
                        val body = request.body.readUtf8()
                        val lost = loseAudioOnce
                        if (lost != null && body.contains(lost)) {
                            loseAudioOnce = null; stored -= lost
                            return MockResponse().setResponseCode(409).setBody("""{"error_code":"missing_objects","missing_objects":[],"missing_audio":["$lost"]}""")
                        }
                        manifests += body
                        commits++
                        MockResponse().setResponseCode(if (commits == 1) 201 else 200).setBody("""{"status":"committed","replaced":${commits > 1}}""")
                    }
                    request.method == "DELETE" && path.startsWith("/v1/backups/sets/") -> MockResponse().setBody("""{"status":"deleted"}""")
                    else -> MockResponse().setResponseCode(404).setBody("""{"error_code":"not_found"}""")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun client(allowed: () -> Boolean = { true }) =
        BackupClient(OkHttpClient(), server.url("/").toString(), "tok-123", sendAllowed = { allowed() }, sleep = {})

    @Test
    fun fiveMegabytePutIsStreamedWithItsRealLength() = runBlocking {
        val bytes = ByteArray(5 * 1024 * 1024) { (it * 7).toByte() }
        val f = tmp.newFile().apply { writeBytes(bytes) }
        val sha = BackupFormat.sha256(bytes)
        assertEquals(BackupClient.Put.CREATED, client().putObject(sha, f))
        val r = requests.single()
        assertEquals((5 * 1024 * 1024).toString(), r.getHeader("Content-Length"))
        assertNull(r.getHeader("Transfer-Encoding"))
        assertEquals("100-continue", r.getHeader("Expect"))
        assertEquals("Bearer tok-123", r.getHeader("Authorization"))
        assertTrue(sha in stored)
    }

    /** The audio's own Wi-Fi-only switch is asked again after the `429 busy` wait. */
    @Test
    fun audioRetryIsHeldWhenItsSwitchRefuses() = runBlocking {
        val server = MockWebServer().apply { enqueue(MockResponse().setResponseCode(429).setBody("""{"error_code":"busy"}""")
            .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.CONTINUE_ALWAYS)); start() }
        var onWifi = true
        val c = BackupClient(OkHttpClient(), server.url("/").toString(), "tok-123", sleep = { onWifi = false })
        val bytes = ByteArray(10)
        val e = runCatching { c.putAudio(BackupFormat.sha256(bytes), 10, { onWifi }) { ByteArrayInputStream(bytes) } }.exceptionOrNull()
        assertTrue("$e", e is io.github.stopthinkingman.kirok.network.bridge.BridgeException.WifiOnlyHold)
        assertEquals(1, server.requestCount)
        server.shutdown()
    }

    /** "Wi‑Fi에서만" off, the audio's own switch on. Runs one PUT and returns how many PUTs reached the bridge, and the error. */
    private fun putWithAudioSwitch(audio: Boolean, http: OkHttpClient, onWifi: () -> Boolean): Pair<Int, Throwable?> = runBlocking {
        requests.clear()
        val bytes = byteArrayOf(4, 5, 6)
        val sha = BackupFormat.sha256(bytes)
        val c = BackupClient(http, server.url("/").toString(), "tok-123", sendAllowed = { true }, sleep = {})
        val error = runCatching {
            runCatching { c.list() } // leaves a pooled connection: only its failure is repeated
            if (audio) c.putAudio(sha, 3, { onWifi() }) { ByteArrayInputStream(bytes) }
            else c.putObject(sha, tmp.newFile().apply { writeBytes(bytes) })
        }.exceptionOrNull()
        requests.count { it.method == "PUT" } to error
    }

    @Test
    fun audioSwitchIsAskedAgainAfterConnecting() {
        for (audio in listOf(true, false)) {
            var onWifi = true
            // No pooling, so the PUT connects by itself; Wi-Fi goes away once that connection is up.
            var connections = 0
            val http = OkHttpClient.Builder().connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.NANOSECONDS))
                .eventListener(object : okhttp3.EventListener() {
                    override fun connectionAcquired(call: okhttp3.Call, connection: okhttp3.Connection) {
                        if (call.request().method == "PUT") { connections++; onWifi = false }
                    }
                }).build()
            val (puts, error) = putWithAudioSwitch(audio, http) { onWifi }
            assertEquals("connected", 1, connections)
            if (audio) assertTrue("$error", error is BridgeException.WifiOnlyHold) else assertNull(error)
            assertEquals("audio=$audio", if (audio) 0 else 1, puts)
        }
    }

    /** OkHttp repeats these by itself; the repeated audio PUT is refused, any other object passes. */
    @Test
    fun audioSwitchIsAskedForResendsByOkHttp() {
        val normal = server.dispatcher
        val repeats: Map<String, () -> MockResponse> = mapOf(
            "307" to { MockResponse().setResponseCode(307).setHeader("Location", "/v1/backups/objects/${BackupFormat.sha256(byteArrayOf(4, 5, 6))}") },
            "308" to { MockResponse().setResponseCode(308).setHeader("Location", "/v1/backups/objects/${BackupFormat.sha256(byteArrayOf(4, 5, 6))}") },
            "408" to { MockResponse().setResponseCode(408) },
            "503" to { MockResponse().setResponseCode(503).setHeader("Retry-After", "0") },
            "dead connection" to { MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) },
        )
        for ((name, answer) in repeats) for (audio in listOf(true, false)) for (change in listOf(true, false)) {
            var onWifi = true
            var first = true
            server.dispatcher = object : ContinueDispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "PUT" || !first) return normal.dispatch(request)
                    first = false
                    requests += request
                    if (change) onWifi = false
                    return answer()
                }
            }
            val (puts, error) = putWithAudioSwitch(audio, OkHttpClient()) { onWifi }
            val where = "$name audio=$audio change=$change"
            if (audio && change) assertTrue("$where: $error", error is BridgeException.WifiOnlyHold) else assertNull(where, error)
            assertEquals(where, if (audio && change) 1 else 2, puts)
        }
        server.dispatcher = normal
    }

    /** Removing the PC copy carries no content: it works on any network, like the bridge's list. */
    @Test
    fun deleteSetPassesWithoutWifi() = runBlocking {
        client { false }.deleteSet("a".repeat(32))
        assertEquals(listOf("DELETE /v1/backups/sets/${"a".repeat(32)}"), requests.map { "${it.method} ${it.path}" })
    }

    private fun db(vararg audio: ByteArray): BackupTestDb {
        val db = BackupTestDb()
        audio.forEachIndexed { i, a -> recording(db, i + 1L, sha = BackupFormat.sha256(a), uri = "content://media/external/audio/media/${i + 1}") }
        return db
    }

    private val stateFile by lazy { File(tmp.root, "state.json") }
    private val staging by lazy { ObjectStaging(tmp.newFolder("staging")) }

    private fun run(
        db: BackupTestDb, c: BackupClient, audio: List<ByteArray>, lastSnapshot: String? = null,
        photos: File? = null, includePhotos: Boolean = false, allowedAudio: (Int) -> Boolean,
    ): Pair<PcBackup.Outcome, Int> = runBlocking {
        var asked = 0
        val port = object : PcBackup.AudioPort {
            override suspend fun allowed(sizeBytes: Long): Boolean = allowedAudio(asked++)
            override fun open(uri: String) = audio.getOrNull(uri.substringAfterLast('/').toInt() - 1)?.let(::ByteArrayInputStream)
        }
        val photoFile: (String) -> File? = { rel -> photos?.let { File(it, rel) } }
        val pc = PcBackup(db, BackupExporter(db, staging, photoFile, emptyList(), includePhotos), staging, c, stateFile, port)
        pc.run(PcBackup.Options(DeviceInfo("a".repeat(32)), null, lastSnapshot)) to asked
    }

    /** Review P1: turning "첨부 사진도 백업" off must not reuse cached units that still reference the photos. */
    @Test
    fun photosOffReSerializesCachedUnitsAndSendsNoPhoto() {
        val db = db(byteArrayOf(1, 2, 3))
        val photos = tmp.newFolder("photos")
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7, 7, 7, 0xFF.toByte(), 0xD9.toByte())
        val photoSha = BackupFormat.sha256(jpeg)
        File(photos, "1").mkdirs(); File(photos, "1/p.jpg").writeBytes(jpeg)
        db.exec("INSERT INTO moments (recordingId, tMs, text, photoPath, origin, createdAtMs) VALUES (1, 9, '사진', '1/p.jpg', 'LIVE', 2)")

        val (first, _) = run(db, client(), emptyList(), photos = photos, includePhotos = true) { false }
        first as PcBackup.Outcome.Done
        assertTrue("photo sent while on", requests.any { it.requestUrl!!.encodedPath == "/v1/backups/objects/$photoSha" })
        assertTrue(manifests.last().contains(photoSha))

        // No edit, no dirty mark: only the setting changed.
        assertEquals(0L, db.count("SELECT COUNT(*) FROM backup_dirty"))
        stored.clear() // a bridge that lost everything would be asked again for whatever the manifest references
        requests.clear(); checkBodies.clear()
        val (second, _) = run(db, client(), emptyList(), lastSnapshot = first.snapshotId, photos = photos, includePhotos = false) { false }
        second as PcBackup.Outcome.Done
        assertTrue("a new snapshot is committed", second.snapshotId != first.snapshotId)
        assertTrue("manifest has no photo hash", !manifests.last().contains(photoSha))
        assertTrue(checkBodies.isNotEmpty())
        assertTrue("check lists no photo", checkBodies.none { it.contains(photoSha) })
        assertEquals(0, requests.count { it.requestUrl!!.encodedPath.endsWith(photoSha) })
        assertTrue("staging pruned", !staging.file(photoSha).exists())
        db.close()
    }

    @Test
    fun wifiOnlyOnMeteredSendsNothing() {
        val db = db(byteArrayOf(1, 2, 3))
        val (out, _) = run(db, client { false }, listOf(byteArrayOf(1, 2, 3))) { true }
        assertEquals(PcBackup.Outcome.Held, out)
        assertEquals(0, server.requestCount)
        // marks survive for the next run
        assertTrue(db.count("SELECT COUNT(*) FROM backup_dirty") > 0)
        db.close()
    }

    @Test
    fun audioGateIsAskedPerFileAndTextCommitsFirst() {
        // file sizes must match the recordings' sizeBytes for nothing here: the SHA check is what decides
        val a1 = ByteArray(1001) { 1 }; val a2 = ByteArray(1002) { 2 }
        val db = db(a1, a2)
        val (out, asked) = run(db, client(), listOf(a1, a2)) { it == 0 }
        out as PcBackup.Outcome.Done
        assertEquals(2, asked)
        assertEquals(1, out.audioUploaded); assertEquals(1, out.audioPending)
        val puts = requests.filter { it.method == "PUT" }.map { it.requestUrl!!.encodedPath }
        val firstCommit = puts.indexOfFirst { "/snapshots/" in it }
        val firstAudio = puts.indexOfFirst { "/audio/" in it }
        assertTrue("text commit before any audio", firstCommit in 0 until firstAudio)
        assertEquals(1, puts.count { "/audio/" in it })
        assertEquals(2, commits) // text commit, then the same snapshot again with the uploaded audio
        val ids = puts.filter { "/snapshots/" in it }.map { it.substringAfterLast('/') }.toSet()
        assertEquals(1, ids.size)
        assertEquals(0L, db.count("SELECT COUNT(*) FROM backup_dirty"))
        db.close()
    }

    @Test
    fun audioWhoseFileChangedIsNeverSent() {
        val a1 = ByteArray(1001) { 1 }
        val db = db(a1)
        val (out, _) = run(db, client(), listOf(ByteArray(1001) { 9 })) { true }
        out as PcBackup.Outcome.Done
        assertEquals(0, out.audioUploaded)
        assertEquals(0, requests.count { "/audio/" in it.requestUrl!!.encodedPath })
        db.close()
    }

    @Test
    fun busyIsRetriedAndErrorCodesAreNotAuthOrOffline() = runBlocking {
        var n = 0
        server.dispatcher = object : ContinueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (n++) {
                0 -> MockResponse().setResponseCode(429).setHeader("Retry-After", "5").setBody("""{"error_code":"busy"}""")
                1 -> MockResponse().setResponseCode(201).setBody("{}")
                2 -> MockResponse().setResponseCode(403).setBody("""{"error_code":"audio_disabled"}""")
                else -> MockResponse().setResponseCode(503).setBody("""{"error_code":"backup_disabled"}""")
            }
        }
        val f = tmp.newFile().apply { writeBytes(byteArrayOf(1)) }
        val sha = BackupFormat.sha256(byteArrayOf(1))
        assertEquals(BackupClient.Put.CREATED, client().putObject(sha, f))
        val e1 = runCatching { client().putAudio(sha, 1) { ByteArrayInputStream(byteArrayOf(1)) } }.exceptionOrNull()
        assertTrue(e1 is BridgeException.Api && e1.code == "audio_disabled")
        val e2 = runCatching { client().check(listOf(sha), emptyList()) }.exceptionOrNull()
        assertTrue(e2 is BridgeException.Api && e2.code == "backup_disabled")
    }

    @Test
    fun checkListsAreChunkedAt5000() = runBlocking {
        val hashes = (0 until 12_001).map { "%064x".format(it) }
        val m = client().check(hashes, hashes.take(3))
        assertEquals(12_001, m.objects.size)
        assertEquals(3, requests.size)
        assertEquals(listOf(5000, 5000, 2001), checkSizes)
    }

    @Test
    fun audioDownloadResumesWithIfRange() = runBlocking {
        val audio = ByteArray(300_000) { (it % 13).toByte() }
        val sha = BackupFormat.sha256(audio)
        server.dispatcher = object : ContinueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val range = request.getHeader("Range")
                return if (range != null && request.getHeader("If-Range") == "\"$sha\"") {
                    val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    MockResponse().setResponseCode(206).setBody(okio.Buffer().write(audio.copyOfRange(from, audio.size)))
                } else MockResponse().setBody(okio.Buffer().write(audio))
            }
        }
        val dir = tmp.newFolder(); val dest = File(dir, sha)
        File(dir, "$sha.part").writeBytes(audio.copyOf(100_000))
        client().downloadAudio(sha, dest)
        assertArrayEquals(audio, dest.readBytes())
        assertEquals("bytes=100000-", requests.single().getHeader("Range"))
    }

    @Test
    fun audioLengthComesFromTheFileNotTheDatabase() {
        val a1 = ByteArray(4321) { 3 }
        val db = BackupTestDb()
        recording(db, 1, sha = BackupFormat.sha256(a1), uri = "content://media/external/audio/media/1")
        db.exec("UPDATE recordings SET sizeBytes = 0 WHERE id = 1") // picker imports can store 0
        val (out, _) = run(db, client(), listOf(a1)) { true }
        out as PcBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        val put = requests.single { "/audio/" in it.requestUrl!!.encodedPath }
        assertEquals("4321", put.getHeader("Content-Length"))
        assertTrue(manifests.last().contains("\"bytes\":4321"))
        db.close()
    }

    @Test
    fun audioTheBridgeLostIsUploadedAndCommittedAgain() {
        val a1 = ByteArray(1001) { 1 }
        val sha = BackupFormat.sha256(a1)
        stored += sha // the check says "present" …
        loseAudioOnce = sha // … but it is gone by the commit
        val db = db(a1)
        val (out, _) = run(db, client(), listOf(a1)) { true }
        out as PcBackup.Outcome.Done
        assertEquals(1, out.audioUploaded)
        assertTrue(sha in stored)
        assertTrue(manifests.last().contains(sha))
        db.close()
    }

    @Test
    fun aRunWithNothingChangedCommitsNothingNew() {
        val db = db(byteArrayOf(1, 2, 3))
        val (first, _) = run(db, client(), listOf(byteArrayOf(1, 2, 3))) { false }
        first as PcBackup.Outcome.Done
        val before = commits
        val (second, _) = run(db, client(), listOf(byteArrayOf(1, 2, 3)), lastSnapshot = first.snapshotId) { false }
        second as PcBackup.Outcome.Done
        assertEquals(before, commits)
        assertEquals(first.snapshotId, second.snapshotId)
        // an edit → a new snapshot
        db.exec("UPDATE recordings SET userNote = 'n' WHERE id = 1")
        run(db, client(), listOf(byteArrayOf(1, 2, 3)), lastSnapshot = first.snapshotId) { false }
        assertEquals(before + 1, commits)
        db.close()
    }

    @Test
    fun completePartialDownloadRestartsAfter416() = runBlocking {
        val audio = ByteArray(1000) { 5 }
        val sha = BackupFormat.sha256(audio)
        server.dispatcher = object : ContinueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return if (request.getHeader("Range") != null) MockResponse().setResponseCode(416)
                else MockResponse().setBody(okio.Buffer().write(audio))
            }
        }
        val dir = tmp.newFolder(); val dest = File(dir, sha)
        File(dir, "$sha.part").writeBytes(ByteArray(1000) { 9 })
        client().downloadAudio(sha, dest)
        assertArrayEquals(audio, dest.readBytes())
        assertEquals(2, requests.size)
    }

    /** Fails after [good] bytes, like a file whose provider goes away. */
    private class BrokenStream(private val data: ByteArray, private val good: Int) : java.io.InputStream() {
        private var pos = 0
        override fun read(): Int = if (pos >= good) throw java.io.IOException("simulated read failure") else data[pos++].toInt() and 0xFF
    }

    private fun runWith(
        db: BackupTestDb, c: BackupClient = client(), route: () -> Boolean = { true }, allowed: (Long) -> Boolean = { true },
        open: (Int) -> java.io.InputStream?,
    ) = runBlocking {
        val port = object : PcBackup.AudioPort {
            override suspend fun allowed(sizeBytes: Long) = allowed(sizeBytes)
            override suspend fun routeAllowed() = route()
            override fun open(uri: String) = open(uri.substringAfterLast('/').toInt())
        }
        PcBackup(db, BackupExporter(db, staging, { null }, emptyList(), false), staging, c, stateFile, port)
            .run(PcBackup.Options(DeviceInfo("a".repeat(32)), null, null))
    }

    /** Every way the first original can fail locally. The number of opens so far tells hashing (1) from sending (2+). */
    @Test
    fun unreadableAudioDoesNotBlockTheFilesBehindItAndIsSentOnceReadable() {
        val a1 = ByteArray(300) { 1 }
        val a2 = ByteArray(400) { 2 }
        val failures = mapOf<String, (Int) -> java.io.InputStream?>(
            "cannot be opened" to { null },
            "permission lost" to { throw SecurityException("simulated") },
            "breaks while hashing" to { BrokenStream(a1, 100) },
            "gone before sending" to { n -> if (n == 1) ByteArrayInputStream(a1) else null },
            "breaks while sending" to { n -> if (n == 1) ByteArrayInputStream(a1) else BrokenStream(a1, 100) },
            "shorter while sending" to { n -> ByteArrayInputStream(if (n == 1) a1 else a1.copyOf(200)) },
        )
        for ((name, fail) in failures) {
            stored.clear(); stateFile.delete()
            val db = db(a1, a2)
            var opens = 0
            val first = runWith(db) { n -> if (n == 1) fail(++opens) else ByteArrayInputStream(a2) }
            assertTrue("$name: $first", first is PcBackup.Outcome.Done)
            assertTrue(name, BackupFormat.sha256(a2) in stored)
            assertFalse(name, BackupFormat.sha256(a1) in stored)
            first as PcBackup.Outcome.Done
            assertFalse("$name: nothing to repeat every minute", first.timedOut || first.held)
            runWith(db) { n -> ByteArrayInputStream(if (n == 1) a1 else a2) }
            assertTrue("$name: sent once readable", BackupFormat.sha256(a1) in stored)
            db.close()
        }
    }

    @Test
    fun networkErrorWhileSendingAudioIsNotTakenForAnUnreadableFile() {
        val a1 = ByteArray(300) { 1 }
        val a2 = ByteArray(400) { 2 }
        val db = db(a1, a2)
        val normal = server.dispatcher
        server.dispatcher = object : ContinueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if ("/audio/" in request.requestUrl!!.encodedPath) {
                    MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                } else normal.dispatch(request)
        }
        var openedSecond = false
        val e = runCatching {
            runWith(db) { n -> if (n == 2) openedSecond = true; ByteArrayInputStream(if (n == 1) a1 else a2) }
        }.exceptionOrNull()
        assertTrue("got $e", e is BridgeException.Offline)
        assertFalse("the run stops at the first network error", openedSecond)
        db.close()
    }

    @Test
    fun audioHeldForWifiCountsAsHeldNotAsUnreadable() {
        val a1 = ByteArray(300) { 1 }
        val db = db(a1)
        val out = runWith(db, route = { false }) { ByteArrayInputStream(a1) } as PcBackup.Outcome.Done
        assertEquals(1, out.audioPending)
        assertTrue(out.held)
        assertFalse(out.timedOut)
        // The size in the DB may be unknown or stale: the real one is asked about before the file is sent.
        db.exec("UPDATE recordings SET sizeBytes = 0")
        val asked = mutableListOf<Long>()
        val again = runWith(db, allowed = { asked += it; it < 300 }) { ByteArrayInputStream(a1) } as PcBackup.Outcome.Done
        assertEquals(listOf(0L, 300L), asked)
        assertTrue(again.held)
        assertTrue(stored.none { it == BackupFormat.sha256(a1) })
        db.close()
    }

    /** Simulates a recording row that cannot be read even column-by-column. */
    private class FailingRecordingSql(private val db: BackupTestDb, private val failId: Long) : BackupSql by db {
        override fun query(sql: String, args: List<Any?>): List<SqlRow> {
            if (args == listOf(failId) && "FROM recordings WHERE id = ?" in sql) throw IllegalStateException("simulated read failure")
            return db.query(sql, args)
        }
    }

    @Test
    fun failedRecordingExportAbortsBackupAndKeepsDirtyMark() {
        val a1 = byteArrayOf(1, 2, 3)
        val db = db(a1)
        db.exec("UPDATE recordings SET userNote = 'dirty' WHERE id = 1")
        assertEquals(1L, db.count("SELECT COUNT(*) FROM backup_dirty"))

        val failing = FailingRecordingSql(db, 1L)
        val port = object : PcBackup.AudioPort {
            override suspend fun allowed(sizeBytes: Long) = true
            override fun open(uri: String) = ByteArrayInputStream(a1)
        }
        val pc = PcBackup(
            failing, BackupExporter(failing, staging, { null }, emptyList(), false), staging, client(), stateFile, port,
        )
        val error = runCatching { runBlocking { pc.run(PcBackup.Options(DeviceInfo("a".repeat(32)), null, null)) } }.exceptionOrNull()
        assertTrue("got $error", error is BackupException.ExportFailed)
        assertEquals(0, commits)
        assertTrue(requests.isEmpty())
        assertEquals("dirty mark must survive a failed export", 1L, db.count("SELECT COUNT(*) FROM backup_dirty"))
        assertFalse("no state is saved after a failed export", stateFile.exists())

        // File/folder export shares the same rule: never silently drop the unreadable recording.
        val exp = BackupExporter(failing, ObjectStaging(tmp.newFolder("stage-fail")), { null }, emptyList(), false)
        val all = runCatching { BackupSnapshots.exportAll(exp, null) }.exceptionOrNull()
        assertTrue("got $all", all is BackupException.ExportFailed)

        // Once the row is readable again, the still-dirty recording is exported and the mark is cleared.
        val (out, _) = run(db, client(), listOf(a1)) { true }
        out as PcBackup.Outcome.Done
        assertEquals(0L, db.count("SELECT COUNT(*) FROM backup_dirty"))
        db.close()
    }

}
