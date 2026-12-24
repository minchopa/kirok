package io.github.stopthinkingman.kirok.network.stt

import android.media.*
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.util.MonoResampler
import kotlinx.coroutines.*
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.roundToInt

class AudioPreparer(cache: File) {
    private val temp = UploadTemp(cache)

    suspend fun <T> withAudio(source: AudioSource, send: suspend (AudioSource) -> T): T = withContext(Dispatchers.IO) {
        if (source.sizeBytes in 1..LIMIT) {
            val supported = when (source.mimeType) {
                "audio/mpeg", "audio/flac", "audio/wav", "audio/x-wav" -> true
                "audio/ogg", "audio/opus" -> source.open().buffered().use {
                    val header = ByteArray(64)
                    val size = it.read(header)
                    size >= 36 && header.decodeToString().let { h -> h.startsWith("OggS") && "OpusHead" in h }
                }
                else -> false
            }
            if (supported) return@withContext send(source.anonymous())
        }
        if (source.sizeBytes > AudioCopy.MAX_BYTES) throw EngineException(AudioCopy.TOO_LARGE)
        val output = temp.create(".ogg")
        try {
            try {
                val input = temp.create(".audio")
                try {
                    source.open().use { from ->
                        input.outputStream().use { out -> AudioCopy.copy(from, out, freeBytes = { temp.usableSpace }) }
                    }
                    convert(input, output)
                } finally { input.delete() }
            } catch (e: CancellationException) { throw e }
            catch (e: EngineException) { throw e }
            // The recording itself is gone or closed to us: the worker has its own words for both.
            catch (e: java.io.FileNotFoundException) { throw e }
            catch (e: SecurityException) { throw e }
            catch (e: Exception) { throw EngineException("$FAILED (${e.javaClass.simpleName})").apply { initCause(e) } }
            if (output.length() !in 1..LIMIT) throw EngineException("변환된 파일이 25MB 한도를 벗어납니다. Gemini를 선택해 주세요.")
            send(AudioSource("audio.ogg", "audio/ogg", output.length(), open = { output.inputStream() }))
        } finally { output.delete() }
    }

    /** Re-encodes the first audio track of [input] as 16 kHz mono Opus. Returns the number of samples written. */
    internal suspend fun convert(input: File, output: File): Long {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.path)
            val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString("mime").orEmpty().startsWith("audio/") }
                ?: throw EngineException(EMPTY)
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            decoder = MediaCodec.createDecoderByType(format.getString("mime")!!)
            decoder.configure(format, null, null, 0)
            decoder.start()
            encoder = MediaCodec.createEncoderByType("audio/opus")
            val opus = MediaFormat.createAudioFormat("audio/opus", OpusFrames.RATE, 1)
            opus.setInteger(MediaFormat.KEY_BIT_RATE, 24000)
            encoder.configure(opus, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
            val sink = OpusSink(encoder, muxer, currentCoroutineContext().job)
            val frames = OpusFrames(sink::queue)
            val info = MediaCodec.BufferInfo()
            var ended = false
            var resampler: MonoResampler? = null
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!ended) {
                    val slot = decoder.dequeueInputBuffer(5000)
                    if (slot >= 0) {
                        val length = extractor.readSampleData(decoder.getInputBuffer(slot)!!, 0)
                        ended = length < 0
                        decoder.queueInputBuffer(slot, 0, maxOf(length, 0), maxOf(extractor.sampleTime, 0L), if (ended) EOS else 0)
                        if (!ended) extractor.advance()
                    }
                }
                val slot = decoder.dequeueOutputBuffer(info, 5000)
                if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) resampler = null
                if (slot < 0) continue
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    if (resampler == null) {
                        val actual = decoder.outputFormat
                        resampler = MonoResampler(actual.getInteger("sample-rate"), actual.getInteger("channel-count").coerceAtLeast(1))
                        encoding = if (actual.containsKey(MediaFormat.KEY_PCM_ENCODING)) actual.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            else AudioFormat.ENCODING_PCM_16BIT
                    }
                    resampler.accept(DecodedPcm.shorts(decoder.getOutputBuffer(slot)!!, info.offset, info.size, encoding), frames::append)
                }
                decoder.releaseOutputBuffer(slot, false)
                if (info.flags and EOS != 0) break
            }
            // Nothing was encoded, so the muxer never started: stopping it would throw.
            if (!frames.finish()) throw EngineException(EMPTY)
            sink.finish()
            muxer.stop()
            return frames.samples
        } finally {
            // Releasing a started muxer stops it, which may throw and would hide the first error or a cancellation.
            runCatching { decoder?.release() }
            runCatching { encoder?.release() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private class OpusSink(val codec: MediaCodec, val muxer: MediaMuxer, val job: Job) {
        var track = -1
        var end = 0L
        val info = MediaCodec.BufferInfo()

        fun finish() {
            put(null, end)
            while (!drain(10000)) job.ensureActive()
            check(track >= 0) { "no output" }
        }

        fun queue(frame: ShortArray, start: Long) {
            put(frame, start)
            end = start + frame.size
        }

        /** Null: the end. */
        private fun put(frame: ShortArray?, start: Long) {
            while (true) {
                job.ensureActive()
                drain(0)
                val slot = codec.dequeueInputBuffer(10000)
                if (slot < 0) continue
                if (frame != null) codec.getInputBuffer(slot)!!.order(ByteOrder.nativeOrder()).asShortBuffer().put(frame)
                codec.queueInputBuffer(slot, 0, (frame?.size ?: 0) * 2, start * 1000000 / OpusFrames.RATE, if (frame == null) EOS else 0)
                return
            }
        }

        fun drain(timeout: Long): Boolean {
            val slot = codec.dequeueOutputBuffer(info, timeout)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (slot >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                    muxer.writeSampleData(track, codec.getOutputBuffer(slot)!!, info)
                codec.releaseOutputBuffer(slot, false)
                return info.flags and EOS != 0
            }
            return false
        }
    }

    companion object {
        private const val EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM
        private const val LIMIT = 25_000_000L
        internal const val FAILED = "오디오 변환에 실패했습니다. 저장 공간을 확인하거나 Gemini를 선택해 주세요."
        internal const val EMPTY = "녹음에 소리 데이터가 없어 전사할 수 없습니다. 파일을 확인해 주세요."
        internal const val UNSUPPORTED = "이 오디오 형식은 변환할 수 없습니다. Gemini를 선택해 주세요."
    }
}

/** The samples of one decoder output buffer as 16-bit PCM. */
internal object DecodedPcm {
    /** Only [size] bytes from [offset] on belong to this output; the rest of the buffer is left over from others. */
    fun shorts(buffer: ByteBuffer, offset: Int, size: Int, encoding: Int): ShortBuffer {
        val part = buffer.duplicate()
        part.clear()
        part.position(offset).limit(offset + size)
        part.order(ByteOrder.nativeOrder())
        return when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> part.asShortBuffer()
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = part.asFloatBuffer()
                ShortBuffer.wrap(ShortArray(floats.remaining()) {
                    val f = floats.get()
                    if (f.isNaN()) 0 else (f * 32768f).coerceIn(-32768f, 32767f).roundToInt().toShort()
                })
            }
            else -> throw EngineException(AudioPreparer.UNSUPPORTED)
        }
    }
}

/** Cuts samples into the 20 ms frames the Opus encoder takes; the last one is filled up with silence. */
internal class OpusFrames(private val send: (frame: ShortArray, start: Long) -> Unit) {
    private val frame = ShortArray(SIZE)
    private var count = 0
    var samples = 0L
        private set

    fun append(sample: Short) {
        frame[count++] = sample
        if (count == SIZE) flush()
    }

    /** False: there was no sound at all. */
    fun finish(): Boolean {
        if (count > 0) {
            frame.fill(0, count, SIZE)
            flush()
        }
        return samples > 0
    }

    private fun flush() {
        send(frame, samples)
        samples += SIZE
        count = 0
    }

    companion object {
        const val RATE = 16_000
        const val SIZE = 320
    }
}

/** Copies the source into cache with the same size/free-space guard as shared imports. */
internal object AudioCopy {
    const val MAX_BYTES = 500L * 1024 * 1024
    const val MIN_FREE_BYTES = 200L * 1024 * 1024
    const val CHECK_EVERY = 8L * 1024 * 1024
    const val TOO_LARGE = "오디오 파일이 너무 커서 변환할 수 없습니다. Gemini를 선택해 주세요."
    const val NO_SPACE = "저장 공간이 부족해 오디오를 변환할 수 없어요. 저장 공간을 확인하거나 Gemini를 선택해 주세요."

    fun copy(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_BYTES,
        minFree: Long = MIN_FREE_BYTES,
        freeBytes: () -> Long = { Long.MAX_VALUE },
        checkEvery: Long = CHECK_EVERY,
    ): Long {
        if (freeBytes() < minFree) throw EngineException(NO_SPACE)
        val buf = ByteArray(64 * 1024)
        var total = 0L
        var sinceCheck = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw EngineException(TOO_LARGE)
            output.write(buf, 0, n)
            sinceCheck += n
            if (sinceCheck >= checkEvery) {
                sinceCheck = 0
                if (freeBytes() < minFree) throw EngineException(NO_SPACE)
            }
        }
        output.flush()
        return total
    }
}
