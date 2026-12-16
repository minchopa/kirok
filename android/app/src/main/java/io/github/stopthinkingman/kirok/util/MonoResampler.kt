package io.github.stopthinkingman.kirok.util

import java.nio.ShortBuffer

/** Integrate PCM over each 16 kHz output interval, retaining fractional frames across decoder buffers. */
class MonoResampler(private val rate: Int, private val channels: Int) {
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
