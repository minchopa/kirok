package io.github.stopthinkingman.kirok.voice

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.ReportStage
import io.github.stopthinkingman.kirok.util.MonoResampler
import java.nio.ByteOrder
import kotlin.math.roundToLong

/**
 * Extracts only the requested spans from a recording with MediaExtractor/MediaCodec and converts them to 16 kHz
 * mono PCM in memory (no temporary audio files). PCM is never written to disk.
 */
class VoiceAudio(private val context: Context) {
    data class Clip(val samples: FloatArray, val channel: String, val sourceSampleRate: Int)

    companion object {
        /** 8 kHz-or-lower source or a call recording → call channel; otherwise mic. */
        fun channelFor(source: RecordingSource, sourceSampleRate: Int): String =
            if (sourceSampleRate <= 8_000 || source == RecordingSource.CALL) VoiceThresholds.CHANNEL_CALL
            else VoiceThresholds.CHANNEL_MIC
    }

    fun extract(uri: String, startMs: Long, endMs: Long, source: RecordingSource): Clip =
        ErrorReporter.during(ReportStage.AUDIO_DECODE) { decode(uri, startMs, endMs, source) }

    private fun decode(uri: String, startMs: Long, endMs: Long, source: RecordingSource): Clip {
        require(endMs > startMs) { "empty span" }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(context, Uri.parse(uri), null)
            } catch (e: Exception) {
                throw VoiceAudioOpenException(e)
            }
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            require(track >= 0 && format != null) { "no audio track" }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            extractor.selectTrack(track)

            val startUs = startMs * 1000L
            val endUs = endMs * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val out = ShortCollector()
            val resampler = MonoResampler(sampleRate, channels)
            val frameUs = 1_000_000.0 / sampleRate
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buffer = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buffer, 0)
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
                if (outIdx >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val ptsUs = info.presentationTimeUs
                        val buffer = codec.getOutputBuffer(outIdx)!!
                        val pcm = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val frames = pcm.remaining() / channels
                        val bufferEndUs = ptsUs + (frames * frameUs).roundToLong()
                        if (frames > 0 && bufferEndUs > startUs && ptsUs < endUs) {
                            val skip = if (startUs > ptsUs) ((startUs - ptsUs) / frameUs).toLong().toInt().coerceIn(0, frames) else 0
                            val endFrame = if (endUs < bufferEndUs) {
                                ((endUs - ptsUs) / frameUs).toLong().toInt().coerceIn(0, frames)
                            } else frames
                            val take = endFrame - skip
                            if (take > 0) {
                                val slice = pcm.slice()
                                slice.position(skip * channels)
                                slice.limit(endFrame * channels)
                                resampler.accept(slice) { out.add(it) }
                            }
                        }
                        if (ptsUs >= endUs) outputDone = true
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            return Clip(out.toFloatArray(), channelFor(source, sampleRate), sampleRate)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private class ShortCollector(initial: Int = 16_000) {
        private var data = ShortArray(initial)
        private var size = 0

        fun add(value: Short) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toFloatArray(): FloatArray = FloatArray(size) { data[it] / 32768f }
    }
}
