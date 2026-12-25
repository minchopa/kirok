package io.github.stopthinkingman.kirok.report

import io.github.stopthinkingman.kirok.network.SendGate
import io.github.stopthinkingman.kirok.network.WifiOnlyHoldException
import io.github.stopthinkingman.kirok.network.oneShot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends the waiting reports, one request each. [allowed] reads the consent from the settings and is asked before every
 * single one, and [Reports.session] again when the connection stands: turned off by then, nothing goes out. [gate] is the
 * Wi-Fi-only rule of all uploads. Of the answer only the status is looked at.
 */
class ReportSender(
    private val url: String,
    private val userAgent: String,
    private val reports: Reports,
    private val allowed: suspend () -> Boolean,
    private val gate: SendGate,
    http: OkHttpClient = client(),
) {
    private val http = gate.install(http)

    /** When to look again. [forWifi]: only the Wi-Fi is missing. */
    data class Next(val delayMs: Long, val forWifi: Boolean = false)

    private enum class Answer { SETTLED, STOP, FAILED, HELD, OFF }

    /** Null when nothing is left to do. Ends at the first failure: what the relay did not take now, the next would meet too. */
    suspend fun pass(): Next? {
        val session = reports.session ?: return null
        repeat(MAX_PER_PASS) {
            if (!allowed() || reports.session != session) return null
            val report = reports.next() ?: return reports.waitMs()?.let { Next(maxOf(it, PAUSE_MS)) }
            val answer = send(report, session)
            currentCoroutineContext().ensureActive()
            when (answer) {
                // Turned off while it was out, perhaps on again: the answer says nothing about what waits now.
                Answer.SETTLED -> reports.within(session) { reports.done(report) }
                Answer.STOP -> { reports.within(session) { reports.stop() }; return null }
                Answer.OFF -> return null
                Answer.HELD -> return Next(PAUSE_MS, forWifi = true)
                Answer.FAILED -> {
                    reports.within(session) { reports.failed(report) }
                    return reports.waitMs()?.let { Next(maxOf(it, ReportQueue.RETRY_MS.first())) }
                }
            }
        }
        return reports.waitMs()?.let { Next(maxOf(it, PAUSE_MS)) }
    }

    private suspend fun send(report: Report, session: Int): Answer {
        // Bytes: a text would add a charset to the type.
        val body = Report.encode(report).toByteArray(Charsets.US_ASCII).toRequestBody("application/json".toMediaType()).oneShot()
        val request = Request.Builder().url(url).header("User-Agent", userAgent).post(body)
            .tag(SendGate::class.java, SendGate { reports.session == session }).build()
        return try {
            gate.check(request)
            when (runInterruptible(Dispatchers.IO) { http.newCall(request).execute().use { it.code } }) {
                in 200..299, 400, 413, 422 -> Answer.SETTLED
                410 -> Answer.STOP
                else -> Answer.FAILED
            }
        } catch (_: WifiOnlyHoldException) {
            if (reports.session == session) Answer.HELD else Answer.OFF
        } catch (_: IOException) {
            Answer.FAILED
        }
    }

    companion object {
        /** The relay takes five a minute from one sender. */
        const val MAX_PER_PASS = 5
        const val PAUSE_MS = 15 * 60 * 1000L
        const val AFTER_START_MS = 30 * 1000L

        /** Its own client: no cookies, no redirects, nothing shared with the clients that carry keys. */
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }
}
