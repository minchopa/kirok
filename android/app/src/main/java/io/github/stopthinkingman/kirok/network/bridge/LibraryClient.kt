package io.github.stopthinkingman.kirok.network.bridge

import io.github.stopthinkingman.kirok.data.backup.BackupFormat
import io.github.stopthinkingman.kirok.data.library.EditAnswer
import io.github.stopthinkingman.kirok.data.library.LibraryJson
import io.github.stopthinkingman.kirok.data.library.WebEdit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * kirok-bridge 0.9.0: the web library and the readable files (WEB_LIBRARY_PLAN §3, §7). Requests go through [BackupClient],
 * so the pairing, the Wi-Fi-only rule before every PUT and POST and the errors are those of the backup.
 */
class LibraryClient(private val http: BackupClient, private val device: String) : io.github.stopthinkingman.kirok.data.library.LibraryRemote {
    init { require(BackupFormat.DEVICE_ID.matches(device)) }

    data class Remote(val docs: Map<String, String>, val edits: List<WebEdit>)
    data class LoginCode(val code: String, val url: String) {
        /** Without a public address the bridge names its local one, which this phone cannot open. */
        fun phoneUrl(bridge: String): String {
            val host = url.toHttpUrlOrNull()?.host
            return if (host == null || host == "localhost" || host == "::1" || host.startsWith("127.")) bridge.trimEnd('/') + "/web/#code=" + code else url
        }

        override fun toString() = "LoginCode"
    }

    private fun url(root: String, vararg path: String) =
        http.base().newBuilder().addPathSegments("v1/$root").also { b -> path.forEach { b.addPathSegment(it) } }.build()

    private fun Map<String, *>.texts(): Map<String, String> =
        entries.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()

    override suspend fun library(): Remote {
        val o = http.callRetrying(Request.Builder().url(url("library", device)).get().build()).second
        return Remote(
            (o["docs"] as? JsonObject).orEmpty().texts(),
            // One edit that cannot be read must not hold up the others.
            (o["edits"] as? JsonArray).orEmpty().mapNotNull { runCatching { LibraryJson.decodeFromJsonElement(WebEdit.serializer(), it) }.getOrNull() },
        )
    }

    override suspend fun putDoc(uid: String, body: ByteArray, sha: String) = put(url("library", device, "docs", uid), body, sha)
    override suspend fun deleteDoc(uid: String) = delete(url("library", device, "docs", uid))

    /** False: it was changed again on the web, or is gone; the next round sees what is there. */
    override suspend fun answer(id: String, a: EditAnswer): Boolean = try {
        http.callRetrying(Request.Builder().url(url("library", device, "edits", id, "result")).post(LibraryJson.encodeToString(EditAnswer.serializer(), a).toRequestBody(JSON)).build())
        true
    } catch (e: BridgeException.Api) {
        if (e.httpCode != 409) throw e
        false
    }

    suspend fun info(name: String, syncedAt: String) {
        val body = buildJsonObject { put("name", name); put("synced_at", syncedAt) }.toString()
        http.callRetrying(Request.Builder().url(url("library", device, "info")).put(body.toRequestBody(JSON)).build())
    }

    suspend fun deleteLibrary() = delete(url("library", device))

    suspend fun loginCode(): LoginCode {
        val o = http.callRetrying(Request.Builder().url(url("web", "login-code")).post("{}".toRequestBody(JSON)).build()).second.texts()
        return LoginCode(o["code"] ?: throw BridgeException.Protocol("no_code"), o["url"].orEmpty())
    }

    suspend fun readable(): Map<String, String> =
        (http.callRetrying(Request.Builder().url(url("readable", device)).get().build()).second["files"] as? JsonObject).orEmpty().texts()

    suspend fun putReadable(name: String, body: ByteArray, sha: String) = put(url("readable", device, name), body, sha)
    suspend fun deleteReadable(name: String) = delete(url("readable", device, name))

    private suspend fun put(url: okhttp3.HttpUrl, body: ByteArray, sha: String) {
        http.callRetrying(Request.Builder().url(url).put(body.toRequestBody(OCTET)).header("X-Content-SHA256", sha).build())
    }

    private suspend fun delete(url: okhttp3.HttpUrl) {
        http.callRetrying(Request.Builder().url(url).delete().build())
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val OCTET = "application/octet-stream".toMediaType()
    }
}
