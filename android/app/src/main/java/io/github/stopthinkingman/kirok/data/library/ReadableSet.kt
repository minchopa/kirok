package io.github.stopthinkingman.kirok.data.library

import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * The readable files as they should be now (WEB_LIBRARY_PLAN §7). What each recording gave the last time is kept in [cache],
 * so only the changed ones are made again; a lost cache costs time, nothing else.
 */
class ReadableSet(
    private val scan: LibraryScan,
    private val viewer: ViewerFiles,
    private val cache: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** [make]: null when the recording cannot be read any more. */
    class Entry(val name: String, val sha: String, val size: Long, val make: () -> ByteArray?)

    /** [index] goes last. Null: there is no recording. */
    class Plan(val files: List<Entry>, val index: Entry?) {
        val all get() = files + listOfNotNull(index)
    }

    @Serializable private data class Sum(val sha: String, val size: Long)
    @Serializable private data class Row(val key: String, val item: DocItem, val md: Sum, val html: Sum)
    @Serializable private data class Index(val of: String, val at: String)
    @Serializable private data class Stored(val rows: Map<Long, Row> = emptyMap(), val index: Index? = null)

    private var last: Pair<Long, LibraryDoc>? = null

    private fun doc(e: LibraryScan.Entry): LibraryDoc? {
        if (e.show != LibraryScan.Show.YES) return null
        last?.takeIf { it.first == e.id }?.let { return it.second }
        return scan.doc(e)?.also { last = e.id to it }
    }

    /** Null: [goesOn] said no. What was made until then is kept. */
    suspend fun plan(goesOn: suspend () -> Boolean = { true }): Plan? {
        val stored = runCatching { LibraryJson.decodeFromString(Stored.serializer(), cache.readText()) }.getOrDefault(Stored())
        val rows = LinkedHashMap<Long, Row>()
        val entries = scan.entries()
        val byId = entries.associateBy { it.id }
        var fresh = 0
        for (e in entries) {
            val old = stored.rows[e.id]?.takeIf { it.item.uid == e.uid }
            when (e.show) {
                LibraryScan.Show.NO, LibraryScan.Show.TRASHED -> continue
                LibraryScan.Show.LEAVE -> { old?.let { rows[e.id] = it }; continue }
                LibraryScan.Show.YES -> Unit
            }
            val key = e.key + viewer.version
            if (old?.key == key) { rows[e.id] = old; continue }
            if (!goesOn()) {
                save(Stored(rows + stored.rows.filterKeys { it !in rows }, stored.index))
                return null
            }
            yield()
            last = null
            val d = doc(e)
            if (d == null) { old?.let { rows[e.id] = it }; continue }
            rows[e.id] = Row(key, d.item(), sum(ReadableMarkdown.render(d)), sum(viewer.doc(d)))
            if (++fresh % SAVE_EVERY == 0) save(Stored(rows + stored.rows.filterKeys { it !in rows }, stored.index))
        }
        val names = ReadableNames.assign(rows.values.map { Triple(it.item.uid, it.item.recordedAt, it.item.title) })
        val items = rows.values.map { r -> names.getValue(r.item.uid).let { r.item.copy(file = "$it.html", md = "$it.md") } }.sortedByDescending { it.recordedAt }
        val of = sum(viewer.version + "\n" + items.joinToString("\n") { LibraryJson.encodeToString(DocItem.serializer(), it) }).sha
        // The time in it is that of the last change, so an unchanged list is the same file.
        val index = stored.index?.takeIf { it.of == of } ?: Index(of, now())
        save(Stored(rows, index))
        val files = rows.flatMap { (id, r) ->
            val name = names.getValue(r.item.uid)
            val e = byId.getValue(id)
            listOf(
                Entry("$name.md", r.md.sha, r.md.size) { doc(e)?.let { ReadableMarkdown.render(it).toByteArray() } },
                Entry("$name.html", r.html.sha, r.html.size) { doc(e)?.let { viewer.doc(it).toByteArray() } },
            )
        }
        if (items.isEmpty()) return Plan(emptyList(), null)
        val page = viewer.index(items, index.at).toByteArray()
        return Plan(files, Entry(ReadableNames.INDEX, sha(page), page.size.toLong()) { page })
    }

    private fun save(s: Stored) = AtomicText.write(cache, LibraryJson.encodeToString(Stored.serializer(), s))
    private fun now() = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(clock()).truncatedTo(ChronoUnit.SECONDS).atZone(ZoneId.systemDefault()))
    private fun sum(text: String) = text.toByteArray().let { Sum(sha(it), it.size.toLong()) }

    companion object {
        private const val SAVE_EVERY = 50
        fun sha(bytes: ByteArray) = io.github.stopthinkingman.kirok.data.backup.BackupFormat.sha256(bytes.inputStream())
    }
}

/** A place that keeps the readable files. */
interface ReadableStore {
    /** The files this app put there: name → SHA-256. No others are ever changed or deleted. */
    suspend fun list(): Map<String, String>
    suspend fun put(name: String, bytes: ByteArray, sha: String)
    suspend fun delete(name: String)
    /** May so much be sent now? */
    suspend fun allowed(bytes: Long): Boolean = true
    /** This one file was refused; the others may still go. */
    fun refused(e: Exception): Boolean = false
}

object ReadableSync {
    /** [left]: stopped before the end. [held]: waits for Wi-Fi. [failed]: refused one by one. */
    data class Result(val sent: Int = 0, val deleted: Int = 0, val failed: Int = 0, val left: Boolean = false, val held: Boolean = false)

    /** What is no longer to be there goes first, the list last. Stopped anywhere, the next run goes on from what is there. */
    suspend fun run(plan: ReadableSet.Plan, store: ReadableStore, goesOn: suspend () -> Boolean = { true }): Result {
        val have = store.list()
        val wanted = plan.all.map { it.name }.toSet()
        var r = Result()
        for (name in have.keys - wanted) {
            if (!goesOn()) return r.copy(left = true)
            store.delete(name)
            r = r.copy(deleted = r.deleted + 1)
        }
        val todo = plan.all.filter { have[it.name] != it.sha }
        if (todo.isEmpty()) return r
        if (!store.allowed(todo.sumOf { it.size })) return r.copy(held = true)
        for (e in todo) {
            if (!goesOn()) return r.copy(left = true)
            val bytes = e.make()
            if (bytes == null) { r = r.copy(failed = r.failed + 1); continue }
            r = try {
                store.put(e.name, bytes, ReadableSet.sha(bytes))
                r.copy(sent = r.sent + 1)
            } catch (x: io.github.stopthinkingman.kirok.network.WifiOnlyHoldException) {
                return r.copy(held = true)
            } catch (x: io.github.stopthinkingman.kirok.network.bridge.BridgeException.WifiOnlyHold) {
                return r.copy(held = true)
            } catch (x: kotlinx.coroutines.CancellationException) {
                throw x
            } catch (x: Exception) {
                if (!store.refused(x)) throw x
                r.copy(failed = r.failed + 1)
            }
        }
        return r
    }

    /** Switched off, and the files are not to stay. */
    suspend fun clear(store: ReadableStore): Int = store.list().keys.onEach { store.delete(it) }.size
}
