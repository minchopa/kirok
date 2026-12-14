package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.util.Hashing
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File

class UpdateDownloader(client: OkHttpClient = updateClient) {
    private val http = client.newBuilder().followRedirects(false).build()

    private fun <T> fetch(asset: HttpUrl, read: (ResponseBody) -> T): T {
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
            fetch(release.apk) { body ->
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
                val expected = fetch(sums) { body ->
                    val entry = Regex("""([a-fA-F0-9]{64})\s+\*?(?:\./)?${Regex.escape(release.name)}""")
                    body.string().lineSequence().mapNotNull { entry.matchEntire(it)?.groupValues?.get(1) }.single()
                }
                check(temp.inputStream().use(Hashing::sha256Hex).equals(expected, ignoreCase = true))
            }
            val apk = File(dir, "kirok-${release.version}.apk")
            check(temp.renameTo(apk))
            return apk
        } finally {
            temp.delete()
        }
    }
}
