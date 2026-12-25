package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.util.Hashing
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File

/** The whole file came, and it is not the one the release names. */
class UpdateHashException : IllegalStateException("Check failed.")

class UpdateDownloader(client: OkHttpClient = updateClient, private val bridge: AppSettings? = null) {
    private val http = client.newBuilder().followRedirects(false).build()

    private fun <T> fetch(asset: HttpUrl, bridgeName: String?, read: (ResponseBody) -> T): T {
        if (bridgeName != null) {
            val request = requireNotNull(bridge).updateRequest("asset/$bridgeName")
            require(request.url == asset)
            http.newCall(request).execute().use {
                check(it.isSuccessful)
                return read(it.body!!)
            }
        }
        var url = asset.checkedAsset()
        repeat(5) {
            val request = Request.Builder().url(url).build()
            http.newCall(request).execute().use { response ->
                if (response.isSuccessful) return read(response.body!!)
                check(response.isRedirect)
                url = requireNotNull(url.resolve(response.header("Location").orEmpty())).checkedAsset(redirect = true)
            }
        }
        error("Too many redirects")
    }

    fun download(cacheDir: File, release: Release, progress: (String) -> Unit): File {
        val dir = File(cacheDir, "exports/updates").apply { mkdirs() }
        val temp = File.createTempFile("update-", ".part", dir)
        try {
            require(!release.viaBridge || release.sums != null)
            fetch(release.apk, release.name.takeIf { release.viaBridge }) { body ->
                val size = body.contentLength()
                val input = body.byteStream()
                temp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        total += n
                        progress(if (size > 0) "${total * 100 / size}%" else "${total / 1024} KB")
                    }
                    check(total > 0 && (size < 0 || total == size))
                }
            }
            release.sums?.let { sums ->
                progress("무결성 확인 중")
                val expected = fetch(sums, "SHA256SUMS".takeIf { release.viaBridge }) { body ->
                    val entry = Regex("""([a-fA-F0-9]{64})\s+\*?(?:\./)?${Regex.escape(release.name)}""")
                    body.string().lineSequence().mapNotNull { entry.matchEntire(it)?.groupValues?.get(1) }.single()
                }
                if (!temp.inputStream().use(Hashing::sha256Hex).equals(expected, ignoreCase = true)) throw UpdateHashException()
            }
            val apk = File(dir, "kirok-${release.version}.apk")
            check(temp.renameTo(apk))
            return apk
        } finally {
            temp.delete()
        }
    }
}
