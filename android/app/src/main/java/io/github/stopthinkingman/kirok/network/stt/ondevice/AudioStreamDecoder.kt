package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.stopthinkingman.kirok.util.MonoResampler
import io.github.stopthinkingman.kirok.util.PerfLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

open class AudioDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The Rust core failed after it had already handed out samples. The caller has consumed part of the stream, so it
 * must start over; [OnDeviceEngine] retries the whole pass once with `mediaCodecOnly`.
 */
class RustDecodeException(message: String) : AudioDecodeException(message)

/**
 * Streams any MediaExtractor/MediaCodec-readable audio file as 16 kHz mono float chunks. Never loads the whole
 * recording into memory; callers (VAD + recognizer) get fixed-size chunks and can checkpoint between them.
 * Full chunks reuse one array: [decode]'s callback must not keep it.
 *
 * The Rust decode core ([RustAudio]) handles AAC-LC/MP3/WAV/FLAC in-process; everything it does not support, or
 * fails to open or decode before the first chunk, goes through MediaCodec. AAC also goes through MediaCodec when
 * the platform decoder's output rate differs from the container's (implicitly signalled SBR/PS, which the Rust
 * core cannot decode). A Rust decode error after samples were handed out throws [RustDecodeException]; the caller
 * starts over with `mediaCodecOnly`.
 */
class AudioStreamDecoder(private val context: Context) {
    suspend fun decode(
        uri: String,
        chunkSamples: Int = 1600,
        mediaCodecOnly: Boolean = false,
        onChunk: (FloatArray) -> Unit,
    ) {
        require(chunkSamples > 0) { "chunk size must be positive" }
        if (!forceMediaCodec && !mediaCodecOnly && decodeRust(uri, chunkSamples, onChunk)) return
        lastKind = "mediacodec"
        PerfLog.mark("decoder", "kind=mediacodec")
        decodeMediaCodec(uri, chunkSamples, onChunk)
    }

    /** With the Rust core or not at all: false when it does not handle the file, and nothing was emitted then. */
    suspend fun decodeFast(uri: String, chunkSamples: Int = 1600, onChunk: (FloatArray) -> Unit): Boolean =
        !forceMediaCodec && decodeRust(uri, chunkSamples, onChunk)

    /** True when the Rust core decoded the whole file; false = not handled, nothing was emitted. */
    private suspend fun decodeRust(uri: String, chunkSamples: Int, onChunk: (FloatArray) -> Unit): Boolean {
        if (!RustAudio.available) return false
        val pfd = try {
            openFd(uri)
        } catch (e: Exception) {
            null
        } ?: return false
        pfd.use {
            if (runCatching { RustAudio.nativeProbe(pfd.fd) }.getOrDefault(-1) != 1) return false
            if (aacNeedsPlatformDecoder(uri)) return false
            val handle = runCatching { RustAudio.nativeOpen(pfd.fd) }.getOrDefault(0L)
            if (handle == 0L) return false
            try {
                val buffer = ByteBuffer.allocateDirect(chunkSamples * 4).order(ByteOrder.nativeOrder())
                val floats = buffer.asFloatBuffer()
                val chunk = FloatArray(chunkSamples)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = RustAudio.nativeRead(handle, buffer)
                    if (n < 0) {
                        val why = runCatching { RustAudio.nativeLastError(handle) }.getOrNull() ?: "unknown"
                        Log.w(TAG, "Rust decode error after $total samples: $why")
                        PerfLog.mark("rust_error", "samples=$total|error=$why")
                        if (total == 0L) return false
                        rustMidStreamFailures.incrementAndGet()
                        throw RustDecodeException("Rust decode error after $total samples: $why")
                    }
                    if (n == 0) break
                    if (total == 0L) {
                        lastKind = "rust"
                        PerfLog.mark("decoder", "kind=rust")
                    }
                    floats.position(0)
                    floats.get(chunk, 0, n)
                    total += n
                    if (n == chunkSamples) onChunk(chunk) else {
                        onChunk(chunk.copyOf(n))
                        break
                    }
                }
                PerfLog.mark("decoder_end", "kind=rust|samples=$total")
                return total > 0
            } finally {
                runCatching { RustAudio.nativeClose(handle) }
            }
        }
    }

    private fun openFd(uri: String): ParcelFileDescriptor? = when {
        uri.startsWith("content://") -> context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")
        uri.startsWith("file://") -> Uri.parse(uri).path?.let { ParcelFileDescriptor.open(File(it), ParcelFileDescriptor.MODE_READ_ONLY) }
        uri.startsWith("/") -> ParcelFileDescriptor.open(File(uri), ParcelFileDescriptor.MODE_READ_ONLY)
        else -> null
    }

    private suspend fun decodeMediaCodec(uri: String, chunkSamples: Int, onChunk: (FloatArray) -> Unit) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            openSource(extractor, uri)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            require(track >= 0 && format != null) { "no audio track" }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val trackRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val trackChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            extractor.selectTrack(track)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var resampler: MonoResampler? = null
            val chunk = FloatArray(chunkSamples)
            var filled = 0
            var shorts = ShortArray(0)
            var floats = FloatArray(0)
            fun emit(pcm: java.nio.ShortBuffer, r: MonoResampler) {
                val len = pcm.remaining()
                if (shorts.size < len) shorts = ShortArray(len)
                pcm.get(shorts, 0, len)
                val cap = r.maxOutput(len)
                if (floats.size < cap) floats = FloatArray(cap)
                val n = r.processFloat(shorts, len, floats)
                var i = 0
                while (i < n) {
                    val take = minOf(n - i, chunkSamples - filled)
                    System.arraycopy(floats, i, chunk, filled, take)
                    filled += take
                    i += take
                    if (filled == chunkSamples) {
                        onChunk(chunk)
                        filled = 0
                    }
                }
            }

            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(inIdx)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = codec.outputFormat
                    val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE).takeIf { it > 0 } ?: trackRate
                    val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT).takeIf { it > 0 } ?: trackChannels
                    resampler = MonoResampler(rate, channels.coerceAtLeast(1))
                } else if (outIdx >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        if (resampler == null) resampler = MonoResampler(trackRate, trackChannels)
                        val pcm = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                        emit(pcm, resampler)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            if (filled > 0) onChunk(chunk.copyOf(filled))
        } catch (e: AudioDecodeException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AudioDecodeException("오디오를 디코딩할 수 없습니다: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * True when the file is AAC and the platform decoder, after a few frames, reports an output sample rate other
     * than the container's: SBR (HE-AAC v1/v2) signalled only inside the stream, which the Rust core would decode as
     * plain LC at half the rate. Also true when the check itself fails (MediaCodec then decides, as before R1).
     */
    private fun aacNeedsPlatformDecoder(uri: String): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            openSource(extractor, uri)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return false
            val format = extractor.getTrackFormat(track)
            if (format.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) return false
            val declared = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            extractor.selectTrack(track)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var fed = 0
            var outputs = 0
            var inputDone = false
            var polls = 0
            while (outputs < SBR_CHECK_OUTPUTS && polls++ < 400) {
                if (!inputDone && fed < SBR_CHECK_FRAMES) {
                    val i = c.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(i, 0, n, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                            fed++
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    if (info.size > 0) outputs++
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            val actual = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (actual != declared) {
                Log.i(TAG, "AAC output rate $actual Hz, container $declared Hz (implicit SBR): MediaCodec decodes")
                PerfLog.mark("decoder_sbr", "declared=$declared|actual=$actual")
                return true
            }
            return false
        } catch (e: Exception) {
            Log.w(TAG, "AAC rate check failed, using MediaCodec: ${e.message}")
            return true
        } finally {
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Duration of the first audio track from the container, or null when it does not say. */
    fun durationMs(uri: String): Long? {
        val extractor = MediaExtractor()
        return try {
            openSource(extractor, uri)
            (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
                ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
                ?.getLong(MediaFormat.KEY_DURATION)?.div(1000)
                ?.takeIf { it > 0 }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        private const val TAG = "KirokDecode"
        /** Frames fed and decoded outputs awaited by [aacNeedsPlatformDecoder]. */
        private const val SBR_CHECK_FRAMES = 16
        private const val SBR_CHECK_OUTPUTS = 3

        /** Perf A/B switch (perf build only sets it): skip the Rust core. */
        @Volatile
        var forceMediaCodec = false

        /** Rust decode errors after the first samples since process start; for tests and perf. */
        val rustMidStreamFailures = java.util.concurrent.atomic.AtomicInteger()

        /** Decoder that produced the samples of the last decode ("rust" or "mediacodec"); for tests and perf. */
        @Volatile
        var lastKind: String? = null
            internal set
    }

    private fun openSource(extractor: MediaExtractor, uri: String) {
        if (uri.startsWith("content://") || uri.startsWith("file://") || uri.startsWith("android.resource://")) {
            extractor.setDataSource(context, Uri.parse(uri), null)
        } else {
            extractor.setDataSource(uri)
        }
    }
}
