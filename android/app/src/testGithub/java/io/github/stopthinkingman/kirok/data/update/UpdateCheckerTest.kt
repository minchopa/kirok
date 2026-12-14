package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.util.Hashing
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCheckerTest {
    @get:Rule val files = TemporaryFolder()
    @get:Rule val server = MockWebServer()

    private val apk = "kirok-0.2.1-github-release.apk"
    private val json = """
        {"tag_name":"v0.2.1","assets":[
          {"name":"other.apk","browser_download_url":"https://github.com/other.apk"},
          {"name":"$apk","browser_download_url":"https://github.com/$apk"},
          {"name":"SHA256SUMS","browser_download_url":"https://objects.githubusercontent.com/sums"}
        ]}
    """.trimIndent()

    // Route validated requests to the local server without weakening production TLS checks.
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        assertTrue(request.url.isHttps)
        chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
    }.build()

    @Test fun numericVersions() {
        assertTrue(isNewer("v0.2.1", "0.2.0"))
        assertTrue(isNewer("0.10.0", "v0.9.99"))
        assertTrue(isNewer("1.0.0", "0.99.99"))
        assertFalse(isNewer("v0.2.1", "0.2.1-debug"))
        assertFalse(isNewer("0.2.2", "0.2.10"))
        assertThrows(IllegalArgumentException::class.java) { isNewer("v1.x.0", "0.2.1") }
    }

    @Test fun latestRelease() {
        server.enqueue(MockResponse().setBody(json))
        val release = UpdateChecker(client).latest("0.2.0")!!
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/repos/Stopthinkingman/kirok/releases/latest", request.path)
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertEquals("0.2.1", release.version)
        assertEquals("https://github.com/$apk", release.apk.toString())
        assertEquals("https://objects.githubusercontent.com/sums", release.sums.toString())
        assertNull(parseRelease(json, "0.2.1"))
        val fallback = parseRelease(json.replace(apk, "x.apk").replace("SHA256SUMS", "notes"), "0.2.0")!!
        assertEquals("other.apk", fallback.name)
        assertNull(fallback.sums)
    }

    @Test fun rejectBadUrls() {
        for (base in listOf("http://github.com", "https://github.com.bad.test", "https://bad@github.com", "https://github.com:8080")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseRelease(json.replace("https://github.com", base), "0.2.0")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseRelease(json.replace("objects.githubusercontent.com", "bad.test"), "0.2.0")
        }
    }

    private fun download() = UpdateDownloader(client).download(files.root, parseRelease(json, "0.2.0")!!) {}

    @Test fun verifiedApk() {
        server.enqueue(MockResponse().setBody("abc"))
        server.enqueue(MockResponse().setBody("${Hashing.sha256Hex("abc")}  $apk\n"))
        val file = download()
        assertEquals("abc", file.readText())
        assertEquals(files.root.resolve("exports/updates"), file.parentFile)
    }

    @Test fun invalidOrMissingHashDeletesDownload() {
        for (line in listOf("${Hashing.sha256Hex("wrong")}  $apk", "${Hashing.sha256Hex("abc")}  other.apk")) {
            server.enqueue(MockResponse().setBody("abc"))
            server.enqueue(MockResponse().setBody(line))
            assertThrows(Exception::class.java) { download() }
            assertTrue(files.root.resolve("exports/updates").listFiles()!!.isEmpty())
        }
    }

    @Test fun untrustedRedirectNeverFollowed() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://bad.test/apk"))
        assertThrows(IllegalArgumentException::class.java) { download() }
        assertEquals(1, server.requestCount)
    }
}
