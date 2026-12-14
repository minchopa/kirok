package io.github.stopthinkingman.kirok.network.stt

import android.media.*
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** Integrate PCM over each 16 kHz output interval, retaining fractional frames across decoder buffers. */
internal class MonoResampler(private val rate: Int, private val channels: Int) {
    private var phase = 0
    private var sum = 0L

    fun accept(pcm: ShortBuffer, emit: (Short) -> Unit) {
        while (pcm.remaining() >= channels) {
            var sample = 0L
            repeat(channels) { sample += pcm.get() }
            var left = 16000
            while (left > 0) {
                val part = minOf(rate - phase, left)
                sum += sample * part
                phase += part
                left -= part
                if (phase == rate) {
                    emit((sum / channels / rate).toShort())
                    phase = 0
                    sum = 0
                }
            }
        }
    }
}

class AudioPreparer(private val cache: File) {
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
        val output = File.createTempFile("stt", ".ogg", cache)
        try {
            try {
                val input = File.createTempFile("stt", ".audio", cache)
                try {
                    source.open().use { from -> input.outputStream().use { from.copyTo(it) } }
                    convert(input, output)
                } finally { input.delete() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw EngineException("오디오 변환에 실패했습니다. 저장 공간을 확인하거나 Gemini를 선택해 주세요.") }
            if (output.length() !in 1..LIMIT) throw EngineException("변환된 파일이 25MB 한도를 벗어납니다. Gemini를 선택해 주세요.")
            send(AudioSource("audio.ogg", "audio/ogg", output.length()) { output.inputStream() })
        } finally { output.delete() }
    }

    private suspend fun convert(input: File, output: File) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.path)
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString("mime")!!.startsWith("audio/") }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            decoder = MediaCodec.createDecoderByType(format.getString("mime")!!)
            decoder.configure(format, null, null, 0)
            decoder.start()
            encoder = MediaCodec.createEncoderByType("audio/opus")
            val opus = MediaFormat.createAudioFormat("audio/opus", 16000, 1)
            opus.setInteger(MediaFormat.KEY_BIT_RATE, 24000)
            encoder.configure(opus, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
            val sink = OpusSink(encoder, muxer, currentCoroutineContext().job)
            val info = MediaCodec.BufferInfo()
            var ended = false
            var resampler: MonoResampler? = null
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
                if (slot < 0) continue
                if (info.size > 0) {
                    val actual = decoder.outputFormat
                    if (resampler == null) resampler = MonoResampler(actual.getInteger("sample-rate"), actual.getInteger("channel-count"))
                    val pcm = decoder.getOutputBuffer(slot)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                    resampler.accept(pcm, sink::append)
                }
                decoder.releaseOutputBuffer(slot, false)
                if (info.flags and EOS != 0) break
            }
            sink.finish()
            muxer.stop()
        } finally {
            decoder?.release()
            encoder?.release()
            muxer?.release()
            extractor.release()
        }
    }

    private class OpusSink(val codec: MediaCodec, val muxer: MediaMuxer, val job: Job) {
        val frame = ShortArray(320)
        var count = 0
        var samples = 0L
        var track = -1
        val info = MediaCodec.BufferInfo()

        fun append(sample: Short) {
            frame[count++] = sample
            if (count == frame.size) queue(false)
        }

        fun finish() {
            if (count > 0) queue(false)
            queue(true)
            while (!drain(10000)) job.ensureActive()
        }

        fun queue(end: Boolean) {
            while (true) {
                job.ensureActive()
                drain(0)
                val slot = codec.dequeueInputBuffer(10000)
                if (slot < 0) continue
                codec.getInputBuffer(slot)!!.order(ByteOrder.nativeOrder()).asShortBuffer().put(frame, 0, count)
                codec.queueInputBuffer(slot, 0, count * 2, samples * 1000000 / 16000, if (end) EOS else 0)
                samples += count
                count = 0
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
    }
}
