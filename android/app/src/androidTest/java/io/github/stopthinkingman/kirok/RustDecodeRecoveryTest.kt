package io.github.stopthinkingman.kirok

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.model.Transcript
import io.github.stopthinkingman.kirok.network.gemini.AudioSource
import io.github.stopthinkingman.kirok.network.gemini.TranscribeListener
import io.github.stopthinkingman.kirok.network.gemini.TranscriptionOptions
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import io.github.stopthinkingman.kirok.network.stt.ondevice.OnDeviceEngine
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
import kotlin.math.sin
import kotlin.random.Random

/**
 * R1: a damaged AAC file that the Rust core starts decoding and then fails on mid-stream still transcribes. The job
 * starts over once with MediaCodec (checkpoint and PCM spool rewritten) and gives the same transcript as a job that
 * used MediaCodec from the start. Two kinds of damage: 4 KB of the audio data overwritten, and 8 KB cut out of the
 * middle of the audio data (the sample offsets after the cut then point at the wrong bytes).
 *
 * Source audio: `files/e2e/diar3.wav` (the on-device test clip) when present, else a synthetic signal, encoded on
 * the device as AAC-LC 48 kHz mono 64 kb/s like the app's recorder. Needs the default on-device model downloaded.
 *   adb shell am instrument -w -e class io.github.stopthinkingman.kirok.RustDecodeRecoveryTest \
 *     io.github.stopthinkingman.kirok.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class RustDecodeRecoveryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "r1-recovery-test").apply { mkdirs() }

    @After
    fun cleanup() {
        AudioStreamDecoder.forceMediaCodec = false
        dir.deleteRecursively()
    }

    @Test
    fun overwrittenBytesRetryWithMediaCodec() = recovers("overwrite", diarize = false) { b, box ->
        val r = Random(7)
        val at = box.middle()
        for (i in at until at + 4096) b[i] = r.nextInt(256).toByte()
        b
    }

    @Test
    fun cutOutBlockRetryWithMediaCodec() = recovers("cut", diarize = true) { b, box ->
        val at = box.middle()
        val cut = 8192
        val out = b.copyOfRange(0, at) + b.copyOfRange(at + cut, b.size)
        val bb = ByteBuffer.wrap(out)
        if (box.largeSize) bb.putLong(box.offset + 8, box.size - cut) else bb.putInt(box.offset, (box.size - cut).toInt())
        out
    }

    /** The top-level mdat box: offset, total size, and whether the size is the 64-bit form (MediaMuxer writes it). */
    private class Box(val offset: Int, val size: Long, val largeSize: Boolean) {
        fun middle(): Int = (offset + size / 2).toInt()
    }

    /** [damage] gets the file bytes and the mdat box, and returns the damaged file. */
    private fun recovers(name: String, diarize: Boolean, damage: (ByteArray, Box) -> ByteArray) {
        assertTrue("library loads", RustAudio.available)
        val clean = File(dir, "clean.m4a")
        encodeAac(source16k(), clean)
        val bytes = clean.readBytes()
        val box = mdatBox(bytes)
        val bad = File(dir, "$name.m4a").apply { writeBytes(damage(bytes, box)) }
        assertEquals("$name: the Rust core accepts the damaged file", 1, probe(bad))

        val failures = AudioStreamDecoder.rustMidStreamFailures.get()
        val retried = transcribe(bad, diarize)
        assertEquals("$name: Rust failed mid-stream once", failures + 1, AudioStreamDecoder.rustMidStreamFailures.get())
        assertEquals("$name: the retry decoded with MediaCodec", "mediacodec", AudioStreamDecoder.lastKind)

        AudioStreamDecoder.forceMediaCodec = true
        val reference = try { transcribe(bad, diarize) } finally { AudioStreamDecoder.forceMediaCodec = false }
        println("R1|$name|words=${retried.words.size}|diarized=${retried.diarized}|note=${retried.diarizeNote}|text=${retried.text.take(80)}")
        assertEquals("$name: same text as a MediaCodec-only job", reference.text, retried.text)
        assertEquals("$name: same word timing", reference.words.map { it.startMs to it.endMs }, retried.words.map { it.startMs to it.endMs })
        assertEquals("$name: same diarization", reference.words.map { it.speaker }, retried.words.map { it.speaker })
        assertEquals("$name: same diarization state", reference.diarized, retried.diarized)
    }

    private fun transcribe(f: File, diarize: Boolean): Transcript = runBlocking {
        val g = (context.applicationContext as KirokApp).graph
        val modelId = g.sttCatalog.defaultModelId(BuildConfig.FLAVOR).orEmpty()
        assertTrue("on-device model $modelId downloaded", g.sttModels.isReady(modelId))
        val engine = OnDeviceEngine(context, g.sttModels, modelId, BuildConfig.FLAVOR, diarizeEnabled = diarize)
        var ref: String? = null
        val listener = object : TranscribeListener {
            override suspend fun onInteractionCreated(interactionId: String) { ref = interactionId }
        }
        try {
            engine.transcribe(
                AudioSource(f.name, "audio/mp4", f.length(), { f.inputStream() }, "file://${f.absolutePath}"),
                TranscriptionOptions(durationMs = 0), listener,
            )
        } finally {
            ref?.let { engine.deleteRemote(it) }
        }
    }

    private fun probe(f: File): Int =
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { RustAudio.nativeProbe(it.fd) }

    private fun mdatBox(b: ByteArray): Box {
        val bb = ByteBuffer.wrap(b)
        var at = 0
        while (at + 8 <= b.size) {
            val small = bb.getInt(at).toLong() and 0xffffffffL
            val large = small == 1L
            val size = when (small) {
                1L -> bb.getLong(at + 8)
                0L -> (b.size - at).toLong()
                else -> small
            }
            if (String(b, at + 4, 4, Charsets.US_ASCII) == "mdat") return Box(at, size, large)
            require(size >= 8) { "box size $size at $at" }
            at += size.toInt()
        }
        error("no mdat box")
    }

    /** 16 kHz mono int16: the test clip from `files/e2e` if present, else 40 s of a gliding two-tone signal. */
    private fun source16k(): ShortArray {
        val wav = File(context.filesDir, "e2e/diar3.wav")
        if (wav.isFile) {
            val b = ByteBuffer.wrap(wav.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            var at = 12
            var channels = 1
            while (at + 8 <= b.limit()) {
                val id = String(b.array(), at, 4, Charsets.US_ASCII)
                val len = b.getInt(at + 4)
                if (id == "fmt ") channels = b.getShort(at + 10).toInt()
                if (id == "data") {
                    val frames = len / 2 / channels
                    return ShortArray(frames) { b.getShort(at + 8 + it * 2 * channels) }
                }
                at += 8 + len + (len and 1)
            }
        }
        return ShortArray(16000 * 40) { i ->
            val t = i / 16000.0
            (6000 * sin(2 * PI * (300 + 200 * sin(t)) * t) * (0.5 + 0.5 * sin(2 * PI * 3 * t))).toInt().toShort()
        }
    }

    /** AAC-LC 48 kHz mono 64 kb/s (the app recorder's format), the 16 kHz source upsampled linearly. */
    private fun encodeAac(src: ShortArray, out: File) {
        val rate = 48_000
        val pcm = ShortArray(src.size * 3) { i ->
            val p = i / 3
            val q = minOf(p + 1, src.size - 1)
            (src[p] + (src[q] - src[p]) * (i % 3) / 3).toShort()
        }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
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
                        val n = minOf(buf.remaining() / 2, pcm.size - offset)
                        val ptsUs = offset.toLong() * 1_000_000 / rate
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
                    track = mux.addTrack(enc.outputFormat)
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
}
