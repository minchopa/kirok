package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.gdrive.DriveAuth
import io.github.stopthinkingman.kirok.data.gdrive.TokenResult
import io.github.stopthinkingman.kirok.network.gdrive.DriveClient
import io.github.stopthinkingman.kirok.network.gdrive.DriveException
import io.github.stopthinkingman.kirok.network.gdrive.DriveFile
import io.github.stopthinkingman.kirok.network.gdrive.UploadMeta
import io.github.stopthinkingman.kirok.network.gdrive.UploadOutcome
import io.github.stopthinkingman.kirok.network.gdrive.UploadStatus
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections

/** M1: Drive REST client on MockWebServer (no real Google account, no token or session URI in errors). */
class DriveClientTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private val auth = FakeDriveAuth()

    private class FakeDriveAuth : DriveAuth {
        var results = ArrayDeque<TokenResult>()
        val invalidated = mutableListOf<String>()
        var disconnected = 0
        override suspend fun token(): TokenResult = if (results.isNotEmpty()) results.removeFirst() else TokenResult.Ok("FAKE-TOKEN-1")
        override suspend fun invalidate(token: String) { invalidated += token }
        override suspend fun disconnect() { disconnected++ }
    }

    @Before fun setUp() = server.start()
    @After fun tearDown() = server.shutdown()

    private fun bearer(token: String) = "Bearer " + token

    private fun client(sleeps: MutableList<Long>? = null) = DriveClient(
        http = OkHttpClient(),
        auth = auth,
        apiBase = server.url("/drive/v3").toString(),
        uploadBase = server.url("/upload/drive/v3").toString(),
        sleep = { sleeps?.add(it) ?: Unit },
        backoffBaseMs = 500,
    )

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return handler(request)
            }
        }
    }

    @Test
    fun folderCreationBodyHasNameMimeTypeParentAndProps() = runBlocking {
        dispatch { MockResponse().setResponseCode(200).setBody("""{"id":"FAKE-folder-1"}""") }
        val id = client().createFolder("Kirok 백업", "root", mapOf("kirokKind" to "root"))
        assertEquals("FAKE-folder-1", id)
        val r = requests.single()
        assertEquals("POST", r.method)
        assertEquals("/drive/v3/files", r.requestUrl!!.encodedPath)
        assertEquals(bearer("FAKE-TOKEN-1"), r.getHeader("Authorization"))
        val body = r.body.readUtf8()
        assertTrue(body.contains("\"name\":\"Kirok 백업\""))
        assertTrue(body.contains("\"mimeType\":\"application/vnd.google-apps.folder\""))
        assertTrue(body.contains("\"parents\":[\"root\"]"))
        assertTrue(body.contains("\"kirokKind\":\"root\""))
    }

    @Test
    fun listPagesRepeatUntilNextPageTokenIsGone() = runBlocking {
        var n = 0
        dispatch {
            n++
            if (n == 1) MockResponse().setBody(
                """{"nextPageToken":"FAKE-page-2","files":[{"id":"a","name":"Kirok-백업-1.kirokbackup.enc","size":"12","createdTime":"2026-12-18T00:00:00Z","appProperties":{"kirokKind":"archive"}}]}""",
            ) else MockResponse().setBody("""{"files":[{"id":"b","name":"Kirok-백업-2.kirokbackup.enc","size":"34"}]}""")
        }
        val files = client().list("appProperties has { key='kirokKind' and value='archive' } and trashed = false", "drive")
        assertEquals(listOf("a", "b"), files.map { it.id })
        assertEquals("12", files[0].size)
        assertEquals(12L, files[0].sizeBytes)
        assertEquals(2, requests.size)
        val q1 = requests[0].requestUrl!!
        assertEquals("/drive/v3/files", q1.encodedPath)
        assertEquals("1000", q1.queryParameter("pageSize"))
        assertEquals("drive", q1.queryParameter("spaces"))
        assertTrue(q1.queryParameter("q")!!.contains("kirokKind"))
        assertTrue(q1.queryParameter("fields")!!.contains("nextPageToken"))
        assertEquals("FAKE-page-2", requests[1].requestUrl!!.queryParameter("pageToken"))
        assertEquals(bearer("FAKE-TOKEN-1"), requests[1].getHeader("Authorization"))
    }

    @Test
    fun resumableStartHasUploadHeadersAndReturnsLocation() = runBlocking {
        val location = server.url("/upload-session?id=FAKE-session-1").toString()
        dispatch { MockResponse().setResponseCode(200).setHeader("Location", location) }
        val got = client().startUpload(UploadMeta("Kirok-백업.kirokbackup.enc", listOf("FAKE-root"), mapOf("kirokKind" to "archive")), 4096)
        assertEquals(location, got)
        val r = requests.single()
        assertEquals("POST", r.method)
        assertEquals("/upload/drive/v3/files", r.requestUrl!!.encodedPath)
        assertEquals("resumable", r.requestUrl!!.queryParameter("uploadType"))
        assertEquals("4096", r.getHeader("X-Upload-Content-Length"))
        assertEquals(bearer("FAKE-TOKEN-1"), r.getHeader("Authorization"))
        val body = r.body.readUtf8()
        assertTrue(body.contains("\"parents\":[\"FAKE-root\"]"))
        assertTrue(body.contains("\"kirokKind\":\"archive\""))
        assertFalse(body.contains("FAKE-TOKEN-1"))
    }

    @Test
    fun aChangedFileIsPatchedUnderTheSameRules() = runBlocking {
        dispatch { MockResponse().setResponseCode(200).setHeader("Location", server.url("/upload-session").toString()) }
        client().startUpdate("FAKE-file", UploadMeta("a.md", appProperties = mapOf("kirokKind" to "readable")), 5)
        val r = requests.single()
        assertEquals("PATCH", r.method)
        assertEquals("/upload/drive/v3/files/FAKE-file", r.requestUrl!!.encodedPath)
        assertEquals("5", r.getHeader("X-Upload-Content-Length"))
        assertFalse(r.body.readUtf8().contains("parents"))
    }

    @Test
    fun chunksUseEightMiBBoundariesAndContentRange() = runBlocking {
        val f = tmp.newFile("big")
        RandomAccessFile(f, "rw").use { it.setLength(DriveClient.CHUNK_SIZE + 1) }
        var n = 0
        dispatch {
            n++
            if (n == 1) MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-${DriveClient.CHUNK_SIZE - 1}")
            else MockResponse().setResponseCode(200).setBody("""{"id":"FAKE-file-9"}""")
        }
        val out = client().uploadFrom(server.url("/upload-session").toString(), f, offset = 0)
        assertEquals(UploadOutcome.Done("FAKE-file-9", DriveClient.CHUNK_SIZE + 1), out)
        assertEquals(2, requests.size)
        val first = requests[0]
        assertEquals("PUT", first.method)
        assertEquals("bytes 0-${DriveClient.CHUNK_SIZE - 1}/${DriveClient.CHUNK_SIZE + 1}", first.getHeader("Content-Range"))
        assertEquals(DriveClient.CHUNK_SIZE.toString(), first.getHeader("Content-Length"))
        val second = requests[1]
        assertEquals("bytes ${DriveClient.CHUNK_SIZE}-${DriveClient.CHUNK_SIZE}/${DriveClient.CHUNK_SIZE + 1}", second.getHeader("Content-Range"))
        assertEquals("1", second.getHeader("Content-Length"))
        assertEquals(bearer("FAKE-TOKEN-1"), second.getHeader("Authorization"))
    }

    @Test
    fun partial308RangeContinuesAtTheNextOffset() = runBlocking {
        val f = tmp.newFile("small").apply { writeBytes(ByteArray(10) { it.toByte() }) }
        var n = 0
        dispatch {
            n++
            if (n == 1) MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-4")
            else MockResponse().setResponseCode(200).setBody("""{"id":"FAKE-file-10"}""")
        }
        val out = client().uploadFrom(server.url("/session").toString(), f, offset = 0)
        assertEquals(UploadOutcome.Done("FAKE-file-10", 10), out)
        assertEquals("bytes 0-9/10", requests[0].getHeader("Content-Range"))
        assertEquals("bytes 5-9/10", requests[1].getHeader("Content-Range"))
    }

    @Test
    fun uploadStatus404IsExpiredAnd308GivesOffset() = runBlocking {
        dispatch { MockResponse().setResponseCode(404).setBody("""{"error":{"code":404}}""") }
        val expired = client().uploadStatus(server.url("/session").toString(), 100)
        assertEquals(UploadStatus.Expired, expired)
        val first = requests.single()
        assertEquals("PUT", first.method)
        assertEquals("bytes */100", first.getHeader("Content-Range"))
        assertEquals("0", first.getHeader("Content-Length"))

        requests.clear()
        dispatch { MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-9") }
        assertEquals(UploadStatus.Resume(10), client().uploadStatus(server.url("/session").toString(), 100))
    }

    @Test
    fun unauthorizedInvalidatesTokenAndRetriesOnce() = runBlocking {
        auth.results = ArrayDeque(listOf(TokenResult.Ok("FAKE-TOKEN-OLD"), TokenResult.Ok("FAKE-TOKEN-NEW")))
        var n = 0
        dispatch {
            n++
            if (n == 1) MockResponse().setResponseCode(401).setBody("""{"error":{"code":401}}""")
            else MockResponse().setBody("""{"user":{"emailAddress":"FAKE-user@example.com"}}""")
        }
        assertEquals("FAKE-user@example.com", client().account())
        assertEquals(listOf("FAKE-TOKEN-OLD"), auth.invalidated)
        assertEquals(bearer("FAKE-TOKEN-OLD"), requests[0].getHeader("Authorization"))
        assertEquals(bearer("FAKE-TOKEN-NEW"), requests[1].getHeader("Authorization"))

        // Second 401 in a row → NeedsReconnect (no third request).
        requests.clear()
        auth.results = ArrayDeque(listOf(TokenResult.Ok("FAKE-TOKEN-A"), TokenResult.Ok("FAKE-TOKEN-B")))
        dispatch { MockResponse().setResponseCode(401) }
        val e = runCatching { client().account() }.exceptionOrNull()
        assertTrue("got $e", e is DriveException.NeedsReconnect)
        assertEquals(2, requests.size)
        assertEquals(listOf("FAKE-TOKEN-OLD", "FAKE-TOKEN-A"), auth.invalidated)
    }

    @Test
    fun storageQuotaExceededIsQuotaFullWithoutRetry() = runBlocking {
        dispatch {
            MockResponse().setResponseCode(403).setBody(
                """{"error":{"code":403,"message":"storageQuotaExceeded","errors":[{"reason":"storageQuotaExceeded","message":"quota"}]}}""",
            )
        }
        val e = runCatching { client().list("q") }.exceptionOrNull()
        assertTrue("got $e", e is DriveException.QuotaFull)
        assertEquals(1, requests.size)
    }

    @Test
    fun rateLimitAnd5xxBackoffExponentiallyUpToThreeRetries() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var n = 0
        dispatch {
            n++
            when (n) {
                1 -> MockResponse().setResponseCode(429).setBody("""{"error":{"code":429,"errors":[{"reason":"rateLimitExceeded"}]}}""")
                2 -> MockResponse().setResponseCode(503).setBody("""{"error":{"code":503,"status":"UNAVAILABLE"}}""")
                3 -> MockResponse().setResponseCode(403).setBody("""{"error":{"code":403,"errors":[{"reason":"userRateLimitExceeded"}]}}""")
                else -> MockResponse().setBody("""{"files":[]}""")
            }
        }
        assertEquals(emptyList<DriveFile>(), client(sleeps).list("q"))
        assertEquals(listOf(500L, 1000L, 2000L), sleeps)
        assertEquals(4, requests.size)

        // Four failures in a row: stops after three retries with a structured error.
        sleeps.clear(); requests.clear(); n = 0
        dispatch { MockResponse().setResponseCode(500).setBody("""{"error":{"code":500,"status":"INTERNAL"}}""") }
        val e = runCatching { client(sleeps).list("q") }.exceptionOrNull()
        assertTrue("got $e", e is DriveException.Api && e.httpCode == 500)
        assertEquals(listOf(500L, 1000L, 2000L), sleeps)
        assertEquals(4, requests.size)
    }

    @Test
    fun downloadResumesWithRangeAndRestartsOn416() = runBlocking {
        val full = ByteArray(300) { (it % 251).toByte() }
        dispatch { r ->
            val range = r.getHeader("Range")
            if (range == "bytes=100-") MockResponse().setResponseCode(206).setBody(okio.Buffer().write(full.copyOfRange(100, full.size)))
            else MockResponse().setBody(okio.Buffer().write(full))
        }
        val dest = File(tmp.root, "gdrive/part")
        dest.parentFile.mkdirs()
        dest.writeBytes(full.copyOf(100))
        val len = client().download("FAKE-id-1", dest, have = 100)
        assertEquals(300L, len)
        assertTrue(dest.readBytes().contentEquals(full))
        val r = requests.single()
        assertEquals("GET", r.method)
        assertEquals("/drive/v3/files/FAKE-id-1", r.requestUrl!!.encodedPath)
        assertEquals("media", r.requestUrl!!.queryParameter("alt"))
        assertEquals("bytes=100-", r.getHeader("Range"))

        // 416 → restart once from zero.
        requests.clear()
        var n = 0
        dispatch {
            n++
            if (n == 1) MockResponse().setResponseCode(416) else MockResponse().setBody(okio.Buffer().write(full))
        }
        dest.writeBytes(ByteArray(999))
        assertEquals(300L, client().download("FAKE-id-1", dest, have = 999))
        assertEquals(2, requests.size)
        assertNull(requests[1].getHeader("Range"))
        assertTrue(dest.readBytes().contentEquals(full))
    }

    @Test
    fun exceptionsNeverCarryTokenOrSessionUri() = runBlocking {
        val session = server.url("/upload-session?id=FAKE-SESSION-URI-SECRET").toString()
        dispatch { MockResponse().setResponseCode(400).setBody("""{"error":{"code":400,"message":"bad","errors":[{"reason":"badRequest"}]}}""") }
        val f = tmp.newFile("x").apply { writeBytes(ByteArray(5)) }
        val e = runCatching { client().uploadFrom(session, f, offset = 0) }.exceptionOrNull()
        assertTrue("got $e", e is DriveException.Api)
        val dump = (e!!.message.orEmpty() + "\n" + e.stackTraceToString())
        assertFalse(dump.contains("FAKE-TOKEN-1"))
        assertFalse(dump.contains("FAKE-SESSION-URI-SECRET"))
        assertFalse(dump.contains("Bearer"))
        assertFalse(e.toString().contains("FAKE-SESSION-URI-SECRET"))
    }

    @Test
    fun deleteSendsDeleteAndTreats404AsGone() = runBlocking {
        dispatch { MockResponse().setResponseCode(204) }
        client().delete("FAKE-file-1")
        assertEquals("DELETE", requests.single().method)
        assertEquals("/drive/v3/files/FAKE-file-1", requests.single().requestUrl!!.encodedPath)
        requests.clear()
        dispatch { MockResponse().setResponseCode(404) }
        client().delete("FAKE-file-1")
    }

    @Test
    fun getFileAsksForTrashedAndTreats404AsGone() = runBlocking {
        dispatch { MockResponse().setResponseCode(200).setBody("""{"id":"FAKE-root","name":"Kirok 백업","trashed":true,"parents":["FAKE-p"]}""") }
        val f = client().getFile("FAKE-root")!!
        assertEquals("FAKE-root", f.id)
        assertTrue(f.trashed)
        assertEquals(listOf("FAKE-p"), f.parents)
        val req = requests.single()
        assertEquals("GET", req.method)
        assertEquals("/drive/v3/files/FAKE-root", req.requestUrl!!.encodedPath)
        assertTrue(req.requestUrl!!.queryParameter("fields")!!.split(",").containsAll(listOf("id", "trashed")))
        requests.clear()
        dispatch { MockResponse().setResponseCode(200).setBody("""{"id":"FAKE-root"}""") }
        assertFalse(client().getFile("FAKE-root")!!.trashed)
        dispatch { MockResponse().setResponseCode(404).setBody("""{"error":{"code":404,"message":"File not found"}}""") }
        assertNull(client().getFile("FAKE-root"))
    }

    @Test
    fun listAsksForParentsAndTrashed() = runBlocking {
        dispatch { MockResponse().setResponseCode(200).setBody("""{"files":[]}""") }
        client().list(io.github.stopthinkingman.kirok.data.backup.DriveBackup.AUDIO_Q)
        val req = requests.single()
        assertTrue(req.requestUrl!!.queryParameter("q")!!.contains("trashed = false"))
        val fields = req.requestUrl!!.queryParameter("fields")!!
        assertTrue(fields.contains("parents") && fields.contains("trashed"))
    }
}
