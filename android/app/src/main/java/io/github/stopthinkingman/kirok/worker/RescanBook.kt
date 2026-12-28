package io.github.stopthinkingman.kirok.worker

import io.github.stopthinkingman.kirok.util.Hashing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Files a scan had to leave out for now (still being written, or not readable), and how often another scan was arranged
 * for each: one minute later, at most [MAX_TRIES] times per file however many scans see it. After that only the usual
 * scans look at it. One small file; a name or address is never in it, only a hash.
 */
class RescanBook(private val file: File) {
    /** [atMs]: when the last extra scan was arranged. [seenMs]: when the file was last seen unfinished. */
    @Serializable
    internal data class Entry(val tries: Int = 0, val atMs: Long = 0, val seenMs: Long = 0)

    @Serializable
    internal data class State(val files: Map<String, Entry> = emptyMap(), val nextAtMs: Long = 0)

    private var cached: State? = null

    /**
     * After a scan: [left] are the files it left out, [seen] all it looked at. True: one more scan is due in [DELAY_MS].
     * While one is arranged already, a file that turns up waits for that one and no try is counted.
     */
    @Synchronized
    fun afterScan(left: Set<String>, seen: Set<String>, nowMs: Long): Boolean {
        val s = read()
        val open = left.map(::key).toSet()
        val finished = seen.map(::key).toSet() - open
        val files = s.files.filter { (k, e) -> k !in finished && (k in open || nowMs - e.seenMs < KEEP_MS) }.toMutableMap()
        for (k in open) files[k] = (files[k] ?: Entry()).copy(seenMs = nowMs)
        val due = open.filter { files.getValue(it).tries < MAX_TRIES }
        val arranged = s.nextAtMs - nowMs in 1..DELAY_MS
        val again = due.isNotEmpty() && !arranged
        if (again) for (k in due) files[k] = files.getValue(k).let { it.copy(tries = it.tries + 1, atMs = nowMs) }
        write(State(files, if (again) nowMs + DELAY_MS else s.nextAtMs))
        return again
    }

    /** May a file whose last reading failed at [lastReadMs] be read once more? Once a day when its tries are used up. */
    @Synchronized
    fun readAgain(uri: String, lastReadMs: Long, nowMs: Long): Boolean {
        val e = read().files[key(uri)] ?: return true
        return e.tries < MAX_TRIES || lastReadMs <= e.atMs || nowMs - lastReadMs >= DAY_MS
    }

    private fun key(uri: String) = Hashing.sha256Hex(uri.byteInputStream()).take(16)

    private fun read(): State = cached
        ?: (runCatching { Json.decodeFromString(State.serializer(), file.readText()) }.getOrNull() ?: State()).also { cached = it }

    private fun write(s: State) {
        if (s == cached) return
        cached = s
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(Json.encodeToString(State.serializer(), s))
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    companion object {
        const val DELAY_MS = 60_000L
        const val MAX_TRIES = 5
        private const val DAY_MS = 24 * 3_600_000L
        private const val KEEP_MS = 7 * DAY_MS
    }
}
