package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.data.model.TranscriptWord
import io.github.stopthinkingman.kirok.report.ReportCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/** Where a recording was cut: samples at 16 kHz between the pieces. */
@Serializable
internal data class SplitPlan(val samples: Long, val cuts: List<Long>, val sound: List<Boolean>) {
    val count: Int get() = cuts.size + 1
    fun start(piece: Int): Long = if (piece == 0) 0 else cuts[piece - 1]
    fun end(piece: Int): Long = if (piece == cuts.size) samples else cuts[piece]
    fun startMs(piece: Int): Long = start(piece) / PER_MS
    fun endMs(piece: Int): Long = end(piece) / PER_MS
    fun ms(piece: Int): Long = (end(piece) - start(piece) + PER_MS - 1) / PER_MS
    val valid: Boolean get() = samples > 0 && sound.size == count && (listOf(0L) + cuts + samples).zipWithNext().all { (a, b) -> a < b }

    private companion object { const val PER_MS = 16L }
}

/** The first line of a file. [terms] stay those of the start. [sent]: how often all of it had left whole before it was cut. */
@Serializable
internal data class SendHead(
    val version: Int = VERSION, val bytes: Long, val durationMs: Long, val model: String, val terms: List<String>,
    val sent: Int = 0, val plan: SplitPlan? = null,
    /** It goes in pieces: the user started over after it had failed whole, or one request does not take it. */
    val inPieces: Boolean = false,
    /** [SendProgress.sentTo] of the file before this one. */
    val to: String? = null,
) {
    companion object { const val VERSION = 1 }
}

/**
 * What has been sent of a recording and what came back. One sent whole is one piece.
 *
 * A piece is [State.OPEN] until its request is about to leave ([State.SENT]). An answer makes it [State.DONE]; a refusal,
 * which costs nothing, puts it back where it was. [State.UNSURE] may have been paid for: it goes out again as [AutoSend]
 * allows, or after the user has heard of it ([State.TOLD]).
 */
internal class SendProgress(val head: SendHead) {
    enum class State { OPEN, SENT, UNSURE, TOLD, DONE }
    enum class Kind { SEND, DONE, REFUSED, UNSURE, TOLD, MATCH }

    /** One line of the file. [free]: a refusal that counts as an empty result. [atMs]: when it was written. [to]: the service it leaves for. */
    @Serializable
    data class Event(
        val kind: Kind, val piece: Int = 0, val ref: String? = null, val code: Int? = null, val ms: Long? = null, val atMs: Long = 0,
        val text: String? = null, val words: List<TranscriptWord>? = null, val costMicros: Long? = null, val free: Boolean = false,
        val to: String? = null,
    )

    class Piece(sent: Int) {
        var state = State.OPEN
            internal set
        /** Times it has left without the user having asked, refusals not counted. */
        var sent = sent
            internal set
        /** The last request that may have been paid for: its line, and with [State.DONE] the result. */
        var last: Event? = null
            internal set
        /** It was turned down for good, and the user has not heard of it yet: the server's status. */
        var refused: Int? = null
            internal set
        internal var before: Triple<State, Int, Event?>? = null
    }

    val plan: SplitPlan? get() = head.plan
    val pieces: List<Piece> = List(plan?.count ?: 1) { Piece(head.sent) }
    private val refs = HashMap<String, Event>()
    /** Where it was sent, whatever came of it, since the user was last asked. It goes nowhere else before that. */
    var sentTo: String? = head.to
        private set
    /** How often matching the speakers was begun. */
    var matches = 0
        private set

    val next: Int? get() = pieces.indexOfFirst { it.state != State.DONE }.takeIf { it >= 0 }
    val done: Int get() = pieces.count { it.state == State.DONE }
    /** Something was said in what came back. */
    val heard: Boolean get() = pieces.any { p -> p.state == State.DONE && (!p.last?.text.isNullOrBlank() || p.last?.words.orEmpty().any { it.text.isNotBlank() }) }
    /** Nothing has left that counts, so nothing holds it to its terms and its model. */
    val untouched: Boolean get() = pieces.all { it.state == State.OPEN && it.sent == 0 }
    fun ms(piece: Int): Long = plan?.ms(piece) ?: head.durationMs

    /** The last that is known of a request. Null: its line was never written, so it never left. */
    fun outcome(ref: String): Event? = refs[ref]

    internal fun fits(e: Event): Boolean = when (e.kind) {
        Kind.TOLD, Kind.MATCH -> true
        else -> e.piece in pieces.indices && !e.ref.isNullOrEmpty()
    }

    internal fun take(e: Event) {
        when (e.kind) {
            Kind.TOLD -> for (p in pieces) {
                sentTo = null
                p.refused = null
                if (p.state == State.SENT || p.state == State.UNSURE) p.state = State.TOLD
                p.sent = 0
            }
            Kind.MATCH -> matches++
            else -> {
                refs[e.ref!!] = e
                val p = pieces[e.piece]
                when (e.kind) {
                    Kind.SEND -> { p.before = Triple(p.state, p.sent, p.last); p.state = State.SENT; p.sent++; p.last = e; p.refused = null; sentTo = e.to.orEmpty() }
                    Kind.DONE -> { p.state = State.DONE; p.last = e }
                    Kind.UNSURE -> { p.state = State.UNSURE; p.last = e }
                    else -> {
                        p.before?.let { (state, sent, last) -> p.state = state; p.sent = sent; p.last = last }
                        p.refused = e.code?.takeIf(AutoSend::refused)
                    }
                }
            }
        }
    }
}

/**
 * One file per recording (`filesDir/stt-sends/<id>.jsonl`): a first line, then one for everything that happens, on the disk
 * before anything follows from it. A line torn by a kill is dropped, like in
 * [io.github.stopthinkingman.kirok.network.stt.ondevice.SttCheckpointStore]; its request had not left. A whole line that
 * cannot be read is something else: what was paid for is not known then, and the file is [Loaded.Broken].
 */
internal class SendStore(
    private val dir: File, private val clock: () -> Long = System::currentTimeMillis,
    /** Of the nearest folder there is: a missing one has no room at all. */
    private val usableSpace: () -> Long = { generateSequence(dir) { it.parentFile }.firstOrNull(File::isDirectory)?.usableSpace ?: Long.MAX_VALUE },
) {
    sealed interface Loaded {
        data object Missing : Loaded
        class Broken(val cause: Throwable) : Loaded
        class Found(val progress: SendProgress) : Loaded
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

    /** The version is a default, and has to be there. */
    private val whole = Json { encodeDefaults = true; explicitNulls = false }

    private fun file(id: Long) = File(dir, "$id$SUFFIX")

    /** For whoever sends: also cuts off a torn end, so that the next line starts on its own. */
    fun open(id: Long): Loaded = synchronized(LOCK) { read(id, repair = true) }

    /** For looking only: a line may just be being written. */
    fun peek(id: Long): Loaded = read(id, repair = false)

    private fun read(id: Long, repair: Boolean): Loaded {
        val f = file(id)
        if (!f.isFile) return Loaded.Missing
        val bytes = try { f.readBytes() } catch (e: IOException) { return Loaded.Broken(e) }
        val whole = bytes.lastIndexOf('\n'.code.toByte()) + 1
        if (whole == 0) return Loaded.Broken(EOFException())
        val progress = runCatching {
            val lines = String(bytes, 0, whole - 1, Charsets.UTF_8).split('\n')
            val head = json.decodeFromString(SendHead.serializer(), lines.first())
            require(head.version == SendHead.VERSION && head.plan?.valid != false)
            SendProgress(head).also { p ->
                for (l in lines.drop(1)) p.take(json.decodeFromString(SendProgress.Event.serializer(), l).also { require(p.fits(it)) })
            }
        }.getOrElse { return Loaded.Broken(it) }
        if (repair && whole < bytes.size) RandomAccessFile(f, "rw").use { it.setLength(whole.toLong()); it.fd.sync() }
        return Loaded.Found(progress)
    }

    /** Starts the file, in place of what there was. */
    fun start(id: Long, head: SendHead): SendProgress = synchronized(LOCK) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no folder")
        val temp = File(dir, "$id$SUFFIX.tmp")
        FileOutputStream(temp).use {
            it.write((whole.encodeToString(SendHead.serializer(), head) + "\n").toByteArray())
            it.fd.sync()
        }
        if (!temp.renameTo(file(id))) throw IOException("not renamed")
        SendProgress(head)
    }

    /** Why [start] or [append] failed, for an error report: making folders, renaming and syncing do not say that the disk is full. */
    fun reportCode(): ReportCode = if (usableSpace() < AudioCopy.MIN_FREE_BYTES) ReportCode.NO_SPACE else ReportCode.STORE

    /** On the disk when it returns, and only then in [progress]. Never makes the file: one deleted meanwhile stays deleted. */
    fun append(id: Long, progress: SendProgress, event: SendProgress.Event) {
        val e = event.copy(atMs = clock())
        write(id, e)
        progress.take(e)
    }

    private fun write(id: Long, e: SendProgress.Event) = synchronized(LOCK) {
        val line = (json.encodeToString(SendProgress.Event.serializer(), e) + "\n").toByteArray()
        val f = file(id)
        if (!f.isFile) throw IOException("gone")
        RandomAccessFile(f, "rw").use {
            val end = it.length()
            it.seek(end)
            try {
                it.write(line)
                it.fd.sync()
            } catch (x: IOException) {
                runCatching { it.setLength(end); it.fd.sync() }
                throw x
            }
        }
    }

    /**
     * The user knows, or asks for another try: what was unsure may go out, and the count starts anew. Nothing is lost when it
     * cannot be written, the user is only asked once more.
     */
    fun told(id: Long) {
        if (file(id).isFile && open(id) is Loaded.Found) runCatching { write(id, SendProgress.Event(SendProgress.Kind.TOLD, atMs = clock())) }
    }

    fun canRestart(id: Long): Boolean = when (val l = peek(id)) {
        Loaded.Missing -> false
        is Loaded.Broken -> true
        is Loaded.Found -> l.progress.plan != null
    }

    /** The user chose to start over. */
    fun restart(id: Long) {
        val p = (peek(id) as? Loaded.Found)?.progress
        if (p == null) delete(id) else start(id, p.head.copy(sent = 0, plan = null, inPieces = true, to = null))
    }

    fun delete(id: Long) {
        synchronized(LOCK) {
            file(id).delete()
            File(dir, "$id$SUFFIX.tmp").delete()
        }
    }

    /** The recordings there are files of. */
    fun ids(): Set<Long> = dir.list().orEmpty().mapNotNullTo(HashSet()) { it.substringBefore('.').toLongOrNull() }

    companion object {
        const val DIR = "stt-sends"
        private const val SUFFIX = ".jsonl"
        /** The screen writes "told" while the worker may be writing its own line. */
        private val LOCK = Any()
    }
}
