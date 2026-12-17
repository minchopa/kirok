package io.github.stopthinkingman.kirok.network.stt.ondevice

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import io.github.stopthinkingman.kirok.util.MonoResampler
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder

class AudioDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Streams any MediaExtractor/MediaCodec-readable audio file as 16 kHz mono float chunks. Never loads the whole
 * recording into memory; callers (VAD + recognizer) get ~100 ms chunks and can checkpoint between them.
 */
class AudioStreamDecoder(private val context: Context) {
    suspend fun decode(uri: String, chunkSamples: Int = 1600, onChunk: (FloatArray) -> Unit) {
        require(chunkSamples > 0) { "chunk size must be positive" }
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
            fun emitSample(sample: Short) {
                chunk[filled++] = sample / 32768f
                if (filled == chunkSamples) {
                    onChunk(chunk.copyOf(filled))
                    filled = 0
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
                        resampler.accept(pcm) { emitSample(it) }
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

    private fun openSource(extractor: MediaExtractor, uri: String) {
        if (uri.startsWith("content://") || uri.startsWith("file://") || uri.startsWith("android.resource://")) {
            extractor.setDataSource(context, Uri.parse(uri), null)
        } else {
            extractor.setDataSource(uri)
        }
    }
}
