package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.util.MonoResampler
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.nio.ShortBuffer
import kotlin.random.Random

/** K3: the array resampler matches the original per-sample implementation sample for sample. */
class MonoResamplerTest {
    /** The pre-K3 implementation, verbatim, as the reference. */
    private class Reference(private val rate: Int, private val channels: Int) {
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

    private fun signal(n: Int, seed: Int): ShortArray {
        val r = Random(seed)
        return ShortArray(n) { i ->
            when {
                i % 997 == 0 -> Short.MIN_VALUE
                i % 991 == 0 -> Short.MAX_VALUE
                else -> (r.nextInt(65536) - 32768).toShort()
            }
        }
    }

    @Test fun matchesReferenceForRatesChannelsAndRaggedBuffers() {
        for (rate in listOf(8000, 11025, 16000, 22050, 32000, 44100, 48000, 96000)) for (channels in listOf(1, 2, 6)) {
            val input = signal(rate * channels * 3 + 17, rate + channels)
            val ref = Reference(rate, channels)
            val expected = ArrayList<Short>()
            val arr = MonoResampler(rate, channels)
            val gotShort = ArrayList<Short>()
            val gotFloat = ArrayList<Float>()
            val viaBuffer = MonoResampler(rate, channels)
            val gotBuffer = ArrayList<Short>()
            val floatTwin = MonoResampler(rate, channels)
            val r = Random(rate * 31 + channels)
            var pos = 0
            while (pos < input.size) {
                // Decoder buffers hold whole frames; sizes vary from 1 frame to ~0.1 s.
                val frames = 1 + r.nextInt(rate / 10)
                val len = minOf(frames * channels, input.size - pos)
                val slice = input.copyOfRange(pos, pos + len)
                ref.accept(ShortBuffer.wrap(slice)) { expected.add(it) }
                val out = ShortArray(arr.maxOutput(len))
                val n = arr.process(slice, len, out)
                for (i in 0 until n) gotShort.add(out[i])
                val outF = FloatArray(floatTwin.maxOutput(len))
                val nf = floatTwin.processFloat(slice, len, outF)
                for (i in 0 until nf) gotFloat.add(outF[i])
                viaBuffer.accept(ShortBuffer.wrap(slice)) { gotBuffer.add(it) }
                pos += len
            }
            val exp = expected.toShortArray()
            assertArrayEquals("rate=$rate ch=$channels", exp, gotShort.toShortArray())
            assertArrayEquals("buffer rate=$rate ch=$channels", exp, gotBuffer.toShortArray())
            assertArrayEquals("float rate=$rate ch=$channels", FloatArray(exp.size) { exp[it] / 32768f }, gotFloat.toFloatArray(), 0f)
        }
    }

    @Test fun trailingPartialFrameIsDroppedLikeBefore() {
        val ref = Reference(44100, 2)
        val expected = ArrayList<Short>()
        val arr = MonoResampler(44100, 2)
        val got = ArrayList<Short>()
        val r = Random(7)
        repeat(200) {
            val slice = signal(1 + r.nextInt(5000), it)
            ref.accept(ShortBuffer.wrap(slice)) { v -> expected.add(v) }
            val out = ShortArray(arr.maxOutput(slice.size))
            val n = arr.process(slice, slice.size, out)
            for (i in 0 until n) got.add(out[i])
        }
        assertArrayEquals(expected.toShortArray(), got.toShortArray())
    }
}
