package io.github.stopthinkingman.kirok.util

import java.nio.ShortBuffer

/**
 * Integrate PCM over each 16 kHz output interval, retaining fractional frames across decoder buffers.
 * Works on whole arrays (no per-sample callback); [process] and [processFloat] give the same samples as the
 * original per-sample version (pinned by MonoResamplerTest).
 */
class MonoResampler(private val rate: Int, private val channels: Int) {
    private var phase = 0
    private var sum = 0L

    /** Upper bound of output samples for [inputShorts] interleaved input samples. */
    fun maxOutput(inputShorts: Int): Int = ((inputShorts / channels).toLong() * 16000 / rate + 2).toInt()

    /**
     * Resamples interleaved [input] (`length` shorts; a trailing partial frame is dropped, as before) and writes
     * 16 kHz mono samples to [out] from [outOffset]. Returns the number written ([out] must hold [maxOutput]).
     */
    fun process(input: ShortArray, length: Int, out: ShortArray, outOffset: Int = 0): Int =
        run(input, length) { i, v -> out[outOffset + i] = v }

    /** Same as [process], as decoder floats (`s / 32768f`). */
    fun processFloat(input: ShortArray, length: Int, out: FloatArray, outOffset: Int = 0): Int =
        run(input, length) { i, v -> out[outOffset + i] = v / 32768f }

    private inline fun run(src: ShortArray, length: Int, store: (Int, Short) -> Unit): Int {
        val frames = length / channels
        var written = 0
        var idx = 0
        val rate = rate
        val channels = channels
        var phase = phase
        var sum = sum
        if (rate == 16000 && channels == 1 && phase == 0) {
            for (f in 0 until frames) store(written++, src[f])
        } else {
            for (f in 0 until frames) {
                var sample = 0L
                for (c in 0 until channels) sample += src[idx++]
                var left = 16000
                while (left > 0) {
                    val part = minOf(rate - phase, left)
                    sum += sample * part
                    phase += part
                    left -= part
                    if (phase == rate) {
                        store(written++, (sum / channels / rate).toShort())
                        phase = 0
                        sum = 0
                    }
                }
            }
        }
        this.phase = phase
        this.sum = sum
        return written
    }

    private var scratchIn = ShortArray(0)
    private var scratchOut = ShortArray(0)

    /** Buffer form for callers that emit samples one by one (voice clips, upload re-encode). */
    fun accept(pcm: ShortBuffer, emit: (Short) -> Unit) {
        val len = pcm.remaining()
        if (scratchIn.size < len) scratchIn = ShortArray(len)
        pcm.get(scratchIn, 0, len)
        val cap = maxOutput(len)
        if (scratchOut.size < cap) scratchOut = ShortArray(cap)
        val n = process(scratchIn, len, scratchOut)
        for (i in 0 until n) emit(scratchOut[i])
    }
}
