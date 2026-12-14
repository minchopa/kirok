package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.BuildConfig
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class Release(val version: String, val name: String, val apk: HttpUrl, val sums: HttpUrl?)

internal fun isNewer(candidate: String, current: String): Boolean {
    fun parts(value: String): List<Long> {
        val version = value.removePrefix("v")
        require(Regex("""[0-9]+\.[0-9]+\.[0-9]+""").matches(version))
        return version.split('.').map(String::toLong)
    }
    val a = parts(candidate)
    val b = parts(current.removeSuffix("-debug"))
    return a.indices.firstOrNull { a[it] != b[it] }?.let { a[it] > b[it] } ?: false
}

internal fun HttpUrl.checkedAsset(redirect: Boolean = false): HttpUrl {
    require(isHttps && port == 443 && username.isEmpty() && password.isEmpty())
    require(host == "github.com" || host == "objects.githubusercontent.com" ||
        (redirect && host == "release-assets.githubusercontent.com"))
    return this
}

internal fun parseRelease(json: String, current: String): Release? {
    val root = Json.parseToJsonElement(json).jsonObject
    val tag = root.getValue("tag_name").jsonPrimitive.content
    if (!isNewer(tag, current)) return null
    val assets = root.getValue("assets").jsonArray.map { it.jsonObject }
    fun JsonObject.name() = getValue("name").jsonPrimitive.content
    fun JsonObject.url() = getValue("browser_download_url").jsonPrimitive.content.toHttpUrl().checkedAsset()
    val apk = assets.firstOrNull { it.name().startsWith("kirok-") && it.name().endsWith("-github-release.apk") }
        ?: assets.firstOrNull { it.name().endsWith(".apk") }
        ?: return null
    require(Regex("""[a-zA-Z0-9._+-]+""").matches(apk.name()))
    val sums = assets.firstOrNull { it.name() == "SHA256SUMS" }
    return Release(tag.removePrefix("v"), apk.name(), apk.url(), sums?.url())
}

internal val updateClient = OkHttpClient.Builder()
    .followRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

class UpdateChecker(client: OkHttpClient = updateClient) {
    private val api = client.newBuilder().callTimeout(15, TimeUnit.SECONDS).followRedirects(false).build()

    fun latest(current: String = BuildConfig.VERSION_NAME): Release? {
        val request = Request.Builder()
            .url("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()
        return api.newCall(request).execute().use {
            check(it.isSuccessful)
            parseRelease(it.body!!.string(), current)
        }
    }
}
