package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import kotlinx.serialization.json.Json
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

    @Test fun abiSplitAssetsFollowTheDevice() {
        val split = """
            {"tag_name":"v0.7.0","assets":[
              {"name":"kirok-0.7.0-github-release-armeabi-v7a.apk","browser_download_url":"https://github.com/v7a"},
              {"name":"kirok-0.7.0-github-release.apk","browser_download_url":"https://github.com/arm64"},
              {"name":"SHA256SUMS","browser_download_url":"https://objects.githubusercontent.com/sums"}
            ]}
        """.trimIndent()
        assertEquals("kirok-0.7.0-github-release.apk", parseRelease(split, "0.6.2", abis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!.name)
        assertEquals("kirok-0.7.0-github-release-armeabi-v7a.apk", parseRelease(split, "0.6.2", abis = listOf("armeabi-v7a", "armeabi"))!!.name)
        assertEquals("kirok-0.7.0-github-release.apk", parseRelease(split, "0.6.2", abis = emptyList())!!.name)
        // A release without the 32-bit asset still offers the main APK.
        val single = split.replace("kirok-0.7.0-github-release-armeabi-v7a.apk", "notes.txt")
        assertEquals("kirok-0.7.0-github-release.apk", parseRelease(single, "0.6.2", abis = listOf("armeabi-v7a"))!!.name)
        // What a 0.6.x updater (first "-github-release.apk" asset) picks from a split release: the arm64 build.
        val names = listOf("kirok-0.7.0-github-release-armeabi-v7a.apk", "kirok-0.7.0-github-release.apk", "SHA256SUMS")
        assertEquals(listOf("kirok-0.7.0-github-release.apk"), names.filter { it.startsWith("kirok-") && it.endsWith("-github-release.apk") })
    }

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

    private val bridge = AppSettings(
        bridgeUrl = "https://bridge.test", bridgeToken = "tok-123",
        bridgeCapabilities = BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"updates":true}"""))
    )
    private val privateJson = json.replace("browser_download_url", "url")
        .replace("https://github.com/", "/v1/updates/asset/")
        .replace("https://objects.githubusercontent.com/sums", "/v1/updates/asset/SHA256SUMS")

    @Test fun privateReleaseWithAuthenticatedAssets() {
        for (code in listOf(404, 403)) {
            server.enqueue(MockResponse().setResponseCode(code))
            server.enqueue(MockResponse().setBody(privateJson))
            server.enqueue(MockResponse().setBody("abc"))
            server.enqueue(MockResponse().setBody("${Hashing.sha256Hex("abc")}  $apk"))
            val target = UpdateChecker(client).latest("0.2.0", bridge)!!
            assertEquals("https://bridge.test/v1/updates/asset/$apk", target.apk.toString())
            assertEquals("abc", UpdateDownloader(client, bridge).download(files.root, target) {}.readText())
            assertNull(server.takeRequest().getHeader("Authorization"))
            for (path in listOf("latest", "asset/$apk", "asset/SHA256SUMS")) {
                val request = server.takeRequest()
                assertEquals("/v1/updates/$path", request.path)
                assertEquals("Bearer ${bridge.bridgeToken}", request.getHeader("Authorization"))
            }
        }
    }

    @Test fun privateReleaseRequiresCapabilityAndTrustedPaths() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(IllegalArgumentException::class.java) {
            UpdateChecker(client).latest("0.2.0", bridge.copy(bridgeCapabilities = AppSettings().bridgeCapabilities))
        }
        assertEquals(1, server.requestCount)
        for (bad in listOf(privateJson.replace("/v1/", "https://bad.test/v1/"), privateJson.replace("SHA256SUMS", "notes"))) {
            assertThrows(IllegalArgumentException::class.java) { parseRelease(bad, "0.2.0", bridge) }
        }
    }

    @Test fun privateAssetRejectsRedirectAndHashMismatch() {
        val release = parseRelease(privateJson, "0.2.0", bridge)!!
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://bad.test/apk"))
        server.enqueue(MockResponse().setBody("abc"))
        server.enqueue(MockResponse().setBody("${Hashing.sha256Hex("wrong")}  $apk"))
        repeat(2) {
            assertThrows(IllegalStateException::class.java) {
                UpdateDownloader(client, bridge).download(files.root, release) {}
            }
            assertTrue(files.root.resolve("exports/updates").listFiles()!!.isEmpty())
        }
    }
}
