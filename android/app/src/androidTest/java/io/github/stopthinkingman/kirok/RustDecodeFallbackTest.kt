package io.github.stopthinkingman.kirok

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.RustAudio
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * R1: formats the Rust decode core does not handle (AMR-NB, HE-AAC, Opus) are refused by its probe and still decode
 * through MediaCodec; HE-AAC signalled only inside the bitstream passes the probe but is caught by the platform
 * decoder's output-rate check; AAC-LC (also at low rates) and WAV go through the Rust core. Fixtures are a 3-second two-tone signal encoded on the
 * device with its own MediaCodec encoders (no audio files in the repository). Run on the device without uninstalling:
 *   adb shell am instrument -w -e class io.github.stopthinkingman.kirok.RustDecodeFallbackTest \
 *     io.github.stopthinkingman.kirok.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class RustDecodeFallbackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "r1-fallback-test").apply { mkdirs() }
    private val seconds = 3

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun tone(rate: Int, channels: Int): ShortArray {
        val frames = rate * seconds
        return ShortArray(frames * channels) { i ->
            val t = (i / channels).toDouble() / rate
            (8000 * (sin(2 * PI * 440 * t) + 0.5 * sin(2 * PI * 1000 * t))).toInt().toShort()
        }
    }

    /**
     * Encodes the tone with the device encoder for [mime] and muxes it into [out]. [implicitCoreChannels] (HE-AAC
     * only) writes the file with implicit SBR signalling: the container gets a plain AAC-LC config at the core rate
     * (half of [rate]) with that many core channels, while the frames keep their SBR (and PS) data. Nothing outside
     * the bitstream then says HE-AAC.
     */
    private fun encode(
        mime: String, rate: Int, channels: Int, bitRate: Int, muxer: Int, out: File, aacProfile: Int? = null,
        implicitCoreChannels: Int? = null,
    ) {
        val pcm = tone(rate, channels)
        val format = MediaFormat.createAudioFormat(mime, rate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            aacProfile?.let { setInteger(MediaFormat.KEY_AAC_PROFILE, it) }
        }
        val enc = MediaCodec.createEncoderByType(mime)
        val mux = MediaMuxer(out.path, muxer)
        try {
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val info = MediaCodec.BufferInfo()
            var offset = 0
            var inputDone = false
            var track = -1
            while (true) {
                if (!inputDone) {
                    val idx = enc.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = enc.getInputBuffer(idx)!!.order(ByteOrder.nativeOrder())
                        val n = minOf(buf.remaining() / 2 / channels * channels, pcm.size - offset)
                        val ptsUs = offset.toLong() / channels * 1_000_000 / rate
                        if (n <= 0) {
                            enc.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.asShortBuffer().put(pcm, offset, n)
                            enc.queueInputBuffer(idx, 0, n * 2, ptsUs, 0)
                            offset += n
                        }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val trackFormat = if (implicitCoreChannels == null) enc.outputFormat else {
                        val core = rate / 2
                        val idx = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
                            .indexOf(core).also { require(it >= 0) { "core rate $core" } }
                        // AudioSpecificConfig: object type 2 (LC), frequency index, channel configuration, 3 zero bits.
                        val asc = byteArrayOf(((2 shl 3) or (idx shr 1)).toByte(), (((idx and 1) shl 7) or (implicitCoreChannels shl 3)).toByte())
                        MediaFormat(enc.outputFormat).apply {
                            setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                            setInteger(MediaFormat.KEY_SAMPLE_RATE, core)
                            setInteger(MediaFormat.KEY_CHANNEL_COUNT, implicitCoreChannels)
                        }
                    }
                    track = mux.addTrack(trackFormat)
                    mux.start()
                } else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) {
                        mux.writeSampleData(track, enc.getOutputBuffer(o)!!, info)
                    }
                    enc.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            runCatching { enc.stop() }
            enc.release()
            runCatching { mux.stop() }
            mux.release()
        }
    }

    private fun writeWav(out: File, rate: Int, channels: Int) {
        val pcm = tone(rate, channels)
        val b = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        b.put("data".toByteArray()).putInt(pcm.size * 2)
        pcm.forEach { b.putShort(it) }
        out.writeBytes(b.array())
    }

    private fun probe(f: File): Int {
        assertTrue("libkirok_audio.so did not load", RustAudio.available)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { RustAudio.nativeProbe(it.fd) }
    }

    /** Decodes through the app decoder; returns (samples, rms of the middle second). */
    private fun decode(f: File): Pair<Int, Double> {
        val all = ArrayList<Float>()
        runBlocking { AudioStreamDecoder(context).decode("file://${f.absolutePath}") { c -> c.forEach { all += it } } }
        val mid = all.subList(minOf(all.size, 16000), minOf(all.size, 32000))
        return all.size to sqrt(mid.sumOf { (it * it).toDouble() } / maxOf(1, mid.size))
    }

    private fun check(f: File, expectProbe: Int, expectKind: String = if (expectProbe == 1) "rust" else "mediacodec") {
        assertTrue("library loads", RustAudio.available)
        assertTrue("${f.name} was written", f.length() > 0)
        assertEquals("${f.name} probe", expectProbe, probe(f))
        val (n, rms) = decode(f)
        assertEquals("${f.name} decoder", expectKind, AudioStreamDecoder.lastKind)
        println("R1|${f.name}|probe=${probe(f)}|samples=$n|rms=${"%.4f".format(rms)}")
        // 3 s at 16 kHz; codecs add or trim up to a few frames.
        assertTrue("${f.name}: $n samples", abs(n - seconds * 16000) < 16000 / 4)
        // The tone has amplitude 0.24 + 0.12; any real decode lands well above 0.1 RMS.
        assertTrue("${f.name}: rms $rms", rms > 0.1)
    }

    @Test
    fun amrNbFallsBackToMediaCodec() {
        val f = File(dir, "tone.3gp")
        encode(MediaFormat.MIMETYPE_AUDIO_AMR_NB, 8000, 1, 12200, MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP, f)
        check(f, expectProbe = 0)
    }

    @Test
    fun heAacFallsBackToMediaCodec() {
        val f = File(dir, "tone-he.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2, 48000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectHE,
        )
        check(f, expectProbe = 0)
    }

    @Test
    fun heAacV2FallsBackToMediaCodec() {
        val f = File(dir, "tone-hev2.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2, 32000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS,
        )
        check(f, expectProbe = 0)
    }

    /** Plain AAC-LC at a low rate stays on the Rust core: the platform decoder's output rate matches the container. */
    @Test
    fun lowRateAacLcUsesTheRustCore() {
        val f = File(dir, "tone-lc16k.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 16000, 1, 24000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectLC,
        )
        check(f, expectProbe = 1)
    }

    /** HE-AAC v1 signalled only in the bitstream: the Rust probe accepts it, the output-rate check sends it to MediaCodec. */
    @Test
    fun implicitHeAacFallsBackToMediaCodec() {
        val f = File(dir, "tone-he-implicit.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2, 48000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectHE, implicitCoreChannels = 2,
        )
        check(f, expectProbe = 1, expectKind = "mediacodec")
    }

    /** HE-AAC v2 (SBR + PS, mono core) signalled only in the bitstream. */
    @Test
    fun implicitHeAacV2FallsBackToMediaCodec() {
        val f = File(dir, "tone-hev2-implicit.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2, 32000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, f,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS, implicitCoreChannels = 1,
        )
        check(f, expectProbe = 1, expectKind = "mediacodec")
    }

    @Test
    fun opusFallsBackToMediaCodec() {
        val f = File(dir, "tone.ogg")
        encode(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 1, 32000, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG, f)
        check(f, expectProbe = 0)
    }

    @Test
    fun aacLcAndWavUseTheRustCore() {
        val aac = File(dir, "tone-lc.m4a")
        encode(
            MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2, 96000, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, aac,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectLC,
        )
        check(aac, expectProbe = 1)
        val wav = File(dir, "tone.wav")
        writeWav(wav, 48000, 2)
        check(wav, expectProbe = 1)
    }

    @Test
    fun unreadableInputIsRefused() {
        val junk = File(dir, "junk.m4a").apply { writeBytes(ByteArray(4096) { (it * 31).toByte() }) }
        assertEquals(0, probe(junk))
        assertEquals(0L, ParcelFileDescriptor.open(junk, ParcelFileDescriptor.MODE_READ_ONLY).use { RustAudio.nativeOpen(it.fd) })
    }
}
