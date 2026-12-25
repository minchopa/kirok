package io.github.stopthinkingman.kirok.voice

import io.github.stopthinkingman.kirok.network.stt.PieceSpeakers
import io.github.stopthinkingman.kirok.network.stt.SpeakerPiece
import io.github.stopthinkingman.kirok.network.stt.ondevice.DiarizeStep
import io.github.stopthinkingman.kirok.network.stt.ondevice.PcmSpool
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportStage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * [ChunkSpeakers] for the pieces a recording was sent in. The recording is decoded once, into a file of samples that every
 * stretch is read from; vectors and samples are gone when it returns. Whatever is missing for it (the model, a decoder that is
 * fast enough, room) means no result, and nothing is fetched or asked for because of it.
 *
 * It holds [heavy] from beginning to end. The caller stops waiting after two minutes, but a native call goes on until it
 * returns: the next heavy job starts only after that, with the memory given back.
 */
internal class PieceVoices(private val dir: File, private val env: Env, private val heavy: Mutex = DiarizeStep.HEAVY) : PieceSpeakers {
    interface Voices : AutoCloseable { fun embed(samples: FloatArray): FloatArray }

    interface Env {
        /** The installed model, held while in use; null when there is none. */
        suspend fun open(): Voices?
        /** False: this phone has no fast decoder for it, and nothing was written. Never the platform's, which takes longer than there is time. */
        suspend fun decode(id: Long, out: PcmSpool.Writer): Boolean
        /** How many people the user has set, 0 when not: a hint. */
        suspend fun people(): Int
        /** After [heavy] was let go: separations that came meanwhile found it held, and ended. */
        suspend fun released()
        fun usableSpace(): Long
    }

    override suspend fun match(recordingId: Long, pieces: List<SpeakerPiece>): List<List<String?>>? = try {
        heavy.withLock {
            // Loading the model and giving it back are native too.
            try { ErrorReporter.during(ReportStage.VOICE_EMBED) { found(recordingId, pieces) } } finally { dir.deleteRecursively() }
        }
    } finally {
        withContext(NonCancellable) { env.released() }
    }

    private suspend fun found(id: Long, pieces: List<SpeakerPiece>): List<List<String?>>? {
        dir.deleteRecursively()
        if (env.usableSpace() < pieces.last().endMs * BYTES_PER_MS + MIN_FREE_BYTES) return null
        val voices = env.open() ?: return null
        voices.use {
            val spool = PcmSpool(dir)
            val key = PcmSpool.postKey(id)
            val decoded = spool.open(key).use { w -> env.decode(id, w).also { if (it) w.finish() } }
            if (!decoded) return null
            val words = RandomAccessFile(spool.file(key), "r").use { pcm ->
                ChunkSpeakers.match(pieces.map { ChunkSpeakers.Chunk(it.startMs, it.words) }, env.people()) { from, to ->
                    samples(pcm, from, to)?.let { s -> try { voices.embed(s) } catch (_: IllegalArgumentException) { null } }
                }
            } ?: return null
            currentCoroutineContext().ensureActive()
            // In the order of the pieces, which is the order in the recording.
            var at = 0
            return pieces.map { p -> words.subList(at, at + p.words.size).map { it.speaker }.also { at += p.words.size } }
        }
    }

    /** A word may be said to end after the recording does. */
    private fun samples(pcm: RandomAccessFile, fromMs: Long, toMs: Long): FloatArray? {
        val from = fromMs.coerceAtLeast(0) * BYTES_PER_MS
        val count = minOf(toMs * BYTES_PER_MS, pcm.length()) - from
        if (count <= 0) return null
        val bytes = ByteArray(count.toInt())
        pcm.seek(from)
        pcm.readFully(bytes)
        val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(shorts.remaining()) { shorts.get(it) / 32768f }
    }

    /** What a killed process left. */
    fun sweep() {
        if (!heavy.tryLock()) return
        try { dir.deleteRecursively() } finally { heavy.unlock() }
    }

    companion object {
        const val DIR = "stt-match"
        private const val BYTES_PER_MS = 32L
        private const val MIN_FREE_BYTES = 200L * 1024 * 1024
    }
}
