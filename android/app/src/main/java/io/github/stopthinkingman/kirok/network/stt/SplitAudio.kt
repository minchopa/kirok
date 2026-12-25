package io.github.stopthinkingman.kirok.network.stt

import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportCode
import io.github.stopthinkingman.kirok.report.ReportStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal interface SplitPieces {
    /** Cuts the recording. */
    suspend fun plan(id: Long, source: AudioSource): SplitPlan
    /** The sound of [piece]. When it has to be made again, so are the others of [needed] that are gone. */
    suspend fun piece(id: Long, plan: SplitPlan, piece: Int, needed: List<Int>, source: AudioSource): AudioSource

    /** The recording gives other samples than the plan was made for. */
    class ChangedException : Exception()
}

/**
 * The pieces of a recording as files (`cacheDir/stt-pieces/<id>-<n>.ogg`). They may vanish at any time: the plan says where
 * they were cut, and the same decoding makes the same ones again.
 *
 * The recording is decoded once, to a file of samples that lives only as long as the pieces are being made: the number of
 * samples has to be known before the first cut, and what a file says about its length may be wrong.
 */
internal class SplitAudio(
    private val cache: File,
    private val decode: suspend (File, (Short) -> Unit) -> Unit,
    private val encode: suspend (File, suspend ((Short) -> Unit) -> Unit) -> Long,
) : SplitPieces {
    constructor(cache: File, preparer: AudioPreparer) : this(
        cache,
        { input, emit -> ErrorReporter.during(ReportStage.AUDIO_DECODE) { preparer.decode(input, emit) } },
        { output, feed -> ErrorReporter.during(ReportStage.AUDIO_DECODE) { preparer.encode(output, feed) } },
    )

    private val temp = UploadTemp(cache)
    private val dir = File(cache, DIR)
    private fun file(id: Long, piece: Int) = File(dir, "$id-$piece.ogg")

    /** Makes all pieces too, as the samples are at hand. */
    override suspend fun plan(id: Long, source: AudioSource): SplitPlan = made(id, source) { pcm, levels, samples ->
        val cuts = SplitCuts.find(levels, samples)
        val ends = cuts.map { it.at } + samples
        val sound = ends.indices.map { i ->
            SplitCuts.hasSound(levels, ((if (i == 0) 0 else ends[i - 1]) / SoundLevels.STEP).toInt(), ((ends[i] + SoundLevels.STEP - 1) / SoundLevels.STEP).toInt())
        }
        SplitPlan(samples, cuts.map { it.at }, sound).also { plan -> for (i in 0 until plan.count) make(id, plan, i, pcm) }
    }

    override suspend fun piece(id: Long, plan: SplitPlan, piece: Int, needed: List<Int>, source: AudioSource): AudioSource = withContext(Dispatchers.IO) {
        if (!good(id, plan, piece)) made(id, source) { pcm, _, samples ->
            if (samples != plan.samples) throw SplitPieces.ChangedException()
            for (i in needed) if (!good(id, plan, i)) make(id, plan, i, pcm)
        }
        val f = file(id, piece)
        AudioSource("audio.ogg", "audio/ogg", f.length(), open = { f.inputStream() })
    }

    private fun good(id: Long, plan: SplitPlan, piece: Int): Boolean =
        file(id, piece).let { f -> f.length() > 0 && runCatching { check(f, plan.end(piece) - plan.start(piece)) }.getOrDefault("unreadable") == null }

    private fun check(f: File, samples: Long): String? = f.inputStream().buffered().use { OggOpusCheck.written(it, samples * (OggOpus.RATE / OpusFrames.RATE)) }

    private suspend fun make(id: Long, plan: SplitPlan, piece: Int, pcm: File) {
        val from = plan.start(piece)
        val count = plan.end(piece) - from
        val part = File(dir, "$id-$piece.part")
        try {
            val written = encode(part) { emit ->
                RandomAccessFile(pcm, "r").use { input ->
                    input.seek(from * 2)
                    val buffer = ByteArray(BLOCK)
                    var left = count * 2
                    while (left > 0) {
                        currentCoroutineContext().ensureActive()
                        val n = minOf(left, buffer.size.toLong()).toInt()
                        input.readFully(buffer, 0, n)
                        for (i in 0 until n step 2) emit(((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort())
                        left -= n
                    }
                }
            }
            check(written == count) { "samples" }
            check(part, count)?.let { throw EngineException("${AudioPreparer.BROKEN} ($it)", reportCode = ReportCode.CONVERT_INVALID) }
            if (!part.renameTo(file(id, piece))) throw IOException("not renamed")
        } finally { part.delete() }
    }

    private suspend fun <T> made(id: Long, source: AudioSource, use: suspend (File, FloatArray, Long) -> T): T = withContext(Dispatchers.IO) {
        if (source.sizeBytes > AudioCopy.MAX_BYTES) throw EngineException(AudioCopy.TOO_LARGE, reportCode = ReportCode.AUDIO_TOO_LARGE)
        dir.mkdirs()
        val pcm = temp.create(".pcm")
        try {
            val levels = SoundLevels()
            val input = temp.create(".audio")
            try {
                source.open().use { from -> input.outputStream().use { out -> AudioCopy.copy(from, out, freeBytes = { temp.usableSpace }) } }
                pcm.outputStream().buffered(BLOCK).use { out ->
                    decode(input) { s ->
                        // Two hours are 230 MB. The phone must not run full over it.
                        if (levels.samples % CHECK_SAMPLES == 0L && temp.usableSpace < AudioCopy.MIN_FREE_BYTES) throw EngineException(AudioCopy.NO_SPACE, reportCode = ReportCode.NO_SPACE)
                        out.write(s.toInt())
                        out.write(s.toInt() shr 8)
                        levels.add(s)
                    }
                }
            } finally { input.delete() }
            if (levels.samples == 0L) throw EngineException(AudioPreparer.EMPTY, reportCode = ReportCode.EMPTY_AUDIO)
            use(pcm, levels.finish(), levels.samples)
        } catch (e: CancellationException) { throw e }
        catch (e: EngineException) { throw e }
        catch (e: SplitPieces.ChangedException) { throw e }
        // The recording itself is gone or closed to us: the worker has its own words for both.
        catch (e: java.io.FileNotFoundException) { throw e }
        catch (e: SecurityException) { throw e }
        catch (e: Exception) { throw EngineException("${AudioPreparer.FAILED} (${e.javaClass.simpleName})", cause = e, reportCode = ReportCode.CONVERT_FAILED) }
        finally { pcm.delete() }
    }

    fun delete(id: Long) { dir.listFiles { f -> f.name.startsWith("$id-") }?.forEach { it.delete() } }

    /** The recordings there are pieces of. */
    fun ids(): Set<Long> = dir.list().orEmpty().mapNotNullTo(HashSet()) { it.substringBefore('-').toLongOrNull() }

    companion object {
        const val DIR = "stt-pieces"
        private const val BLOCK = 64 * 1024
        private const val CHECK_SAMPLES = 16_000L * 60
    }
}
