package io.github.stopthinkingman.kirok.network

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** How far one call has come. The kind of an exception does not tell: a timeout may be of the connection or of the answer. */
internal class Wire : EventListener() {
    @Volatile private var begun = false
    @Volatile private var leaving = false
    /** Known for certain: the call began, and not even its headers were about to be written. */
    val untouched get() = begun && !leaving
    override fun callStart(call: Call) { begun = true }
    override fun requestHeadersStart(call: Call) { leaving = true }

    companion object {
        /**
         * For requests that may cost something. OkHttp repeats none of them, and each goes on a connection of its own: one that
         * the server has closed since would take the request with it, and that looks like a lost answer.
         */
        fun once(http: OkHttpClient): OkHttpClient.Builder = http.newBuilder().retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
    }
}
