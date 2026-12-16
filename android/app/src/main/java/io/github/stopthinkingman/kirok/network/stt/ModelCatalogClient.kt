package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.util.await
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Fetches the static `models.json` catalog from GitHub without sending any user or device identifiers.
 * Always validates the payload against [ModelCatalog.parse] before returning it.
 */
class ModelCatalogClient(
    http: OkHttpClient,
    private val url: String = ModelCatalog.DEFAULT_URL,
) {
    private val client = http.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** Returns the validated raw JSON string, or null if unreachable / invalid / too large. */
    suspend fun fetchRaw(appVersion: Int = BuildConfig.VERSION_CODE): String? {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(req).await().use { res ->
                if (!res.isSuccessful) return null
                val source = res.body?.source() ?: return null
                // Cap response size to prevent memory abuse if an upstream file is unexpectedly large.
                if (source.request(MAX_BYTES + 1)) return null
                val raw = source.readUtf8()
                raw.takeIf { ModelCatalog.parse(it, appVersion) != null }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_BYTES = 64L * 1024L
    }
}
