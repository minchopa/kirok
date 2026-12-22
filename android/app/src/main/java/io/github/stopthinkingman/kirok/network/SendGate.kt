package io.github.stopthinkingman.kirok.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.net.ProtocolException

/**
 * "Wi‑Fi에서만": the request was not sent because the active route is not (or not certainly) Wi-Fi. Not a failure: the
 * caller goes back to waiting for Wi-Fi without counting an attempt. A [ProtocolException], because OkHttp never
 * recovers from one: the refused request is not tried again on another route.
 */
class WifiOnlyHoldException : ProtocolException("wifi_only_hold")

/**
 * The Wi-Fi-only rule asked for every single POST and PUT, with the latest settings and route. GET (polling, restore)
 * and DELETE (remote clean-up) carry no user content and always pass.
 *  - [check]: right before the call, so nothing is even connected while blocked.
 *  - [install]: at the wire, after connecting. OkHttp repeats some requests by itself (dead connection, 307/308, 408,
 *    503 with `Retry-After: 0`) and connecting can take long; those requests are asked about here.
 *
 * A request with a rule of its own (the audio's Wi-Fi-only switch) carries it as a [SendGate] tag; both must allow it.
 */
class SendGate(private val allowed: suspend () -> Boolean) {
    suspend fun check(request: Request) {
        if (gated(request) && !isOpenFor(request)) throw WifiOnlyHoldException()
    }

    fun install(http: OkHttpClient): OkHttpClient = http.newBuilder().addNetworkInterceptor { chain ->
        // Only an IOException may leave an interceptor, so a cancelled read counts as unknown too.
        if (gated(chain.request()) && !runCatching { runBlocking { isOpenFor(chain.request()) } }.getOrDefault(false)) throw WifiOnlyHoldException()
        chain.proceed(chain.request())
    }.build()

    /** Unknown (settings or route unreadable) = refused. */
    suspend fun isOpen(): Boolean = try {
        allowed()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun isOpenFor(request: Request) = isOpen() && request.tag(SendGate::class.java)?.isOpen() != false

    private fun gated(request: Request) = request.method != "GET" && request.method != "HEAD" && request.method != "DELETE"

    companion object {
        val OPEN = SendGate { true }
    }
}

/** A body OkHttp must never send twice by itself (a paid request whose response was lost). */
fun RequestBody.oneShot(): RequestBody {
    val body = this
    return object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }
}
