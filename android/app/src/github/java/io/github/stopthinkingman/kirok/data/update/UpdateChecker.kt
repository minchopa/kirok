package io.github.stopthinkingman.kirok.data.update

import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class Release(val version: String, val name: String, val apk: HttpUrl, val sums: HttpUrl?, val viaBridge: Boolean = false)

internal fun AppSettings.updateUrl(path: String): HttpUrl {
    require(bridgeConfigured && bridgeCapabilities.updates)
    return bridgeUrl.trimEnd('/').toHttpUrl().newBuilder().addPathSegments("v1/updates/$path").build()
}

internal fun AppSettings.updateRequest(path: String) = Request.Builder()
    .url(updateUrl(path)).header("Authorization", "Bearer $bridgeToken").build()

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

/**
 * GitHub release APKs are split per ABI (since the ABI split): the arm64-v8a build keeps the legacy name
 * `kirok-<v>-github-release.apk` (what older app versions pick), the 32-bit build is
 * `kirok-<v>-github-release-armeabi-v7a.apk`. A device without arm64 takes the 32-bit asset.
 */
internal const val ARMV7_SUFFIX = "-github-release-armeabi-v7a.apk"

internal fun deviceAbis(): List<String> = runCatching { android.os.Build.SUPPORTED_ABIS?.toList() }.getOrNull().orEmpty()

internal fun parseRelease(json: String, current: String, bridge: AppSettings? = null, abis: List<String> = deviceAbis()): Release? {
    val root = Json.parseToJsonElement(json).jsonObject
    val tag = root.getValue("tag_name").jsonPrimitive.content
    if (!isNewer(tag, current)) return null
    val assets = root.getValue("assets").jsonArray.map { it.jsonObject }
    fun JsonObject.name() = getValue("name").jsonPrimitive.content
    fun JsonObject.url(): HttpUrl {
        if (bridge == null) return getValue("browser_download_url").jsonPrimitive.content.toHttpUrl().checkedAsset()
        val path = "asset/" + name()
        val relative = (get("url") ?: getValue("browser_download_url")).jsonPrimitive.content
        require(relative == "/v1/updates/$path")
        return bridge.updateUrl(path)
    }
    val want32 = abis.isNotEmpty() && "arm64-v8a" !in abis && "armeabi-v7a" in abis
    val apk = assets.firstOrNull { want32 && it.name().startsWith("kirok-") && it.name().endsWith(ARMV7_SUFFIX) }
        ?: assets.firstOrNull { it.name().startsWith("kirok-") && it.name().endsWith("-github-release.apk") }
        ?: assets.firstOrNull { it.name().endsWith(".apk") }
        ?: return null
    require(Regex("""[a-zA-Z0-9._+-]+""").matches(apk.name()))
    val sums = assets.firstOrNull { it.name() == "SHA256SUMS" }
    require(bridge == null || sums != null)
    return Release(tag.removePrefix("v"), apk.name(), apk.url(), sums?.url(), bridge != null)
}

internal val updateClient = OkHttpClient.Builder()
    .followRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

class UpdateChecker(client: OkHttpClient = updateClient) {
    private val api = client.newBuilder().callTimeout(15, TimeUnit.SECONDS).followRedirects(false).build()

    fun latest(current: String = BuildConfig.VERSION_NAME, bridge: AppSettings? = null): Release? {
        val request = Request.Builder()
            .url("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()
        api.newCall(request).execute().use {
            if (it.isSuccessful) return parseRelease(it.body!!.string(), current)
            check(it.code == 403 || it.code == 404)
        }
        val settings = requireNotNull(bridge)
        return api.newCall(settings.updateRequest("latest")).execute().use {
            check(it.isSuccessful)
            parseRelease(it.body!!.string(), current, settings)
        }
    }
}
