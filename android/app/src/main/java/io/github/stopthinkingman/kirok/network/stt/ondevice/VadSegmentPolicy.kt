package io.github.stopthinkingman.kirok.network.stt.ondevice

/** Pure VAD segment post-processing: hard per-model maximum length and minimum (padded) length. */
object VadSegmentPolicy {
    data class Piece(val startSample: Long, val samples: FloatArray)

    /** Splits a segment into contiguous pieces no longer than [maxMs] (per-model hard cap). */
    fun split(startSample: Long, samples: FloatArray, sampleRate: Int, maxMs: Int): List<Piece> {
        if (samples.isEmpty() || maxMs <= 0) return if (samples.isEmpty()) emptyList() else listOf(Piece(startSample, samples))
        val maxSamples = ((maxMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(1)
        if (samples.size <= maxSamples) return listOf(Piece(startSample, samples))
        val out = ArrayList<Piece>((samples.size + maxSamples - 1) / maxSamples)
        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + maxSamples, samples.size)
            out += Piece(startSample + offset, samples.copyOfRange(offset, end))
            offset = end
        }
        return out
    }

    /** Pads the tail with silence to [minMs] so short clips still produce output (Nemotron streaming). */
    fun padToMin(samples: FloatArray, sampleRate: Int, minMs: Int): FloatArray {
        if (minMs <= 0 || samples.isEmpty()) return samples
        val minSamples = ((minMs.toLong() * sampleRate) / 1000L).toInt().coerceAtLeast(1)
        if (samples.size >= minSamples) return samples
        return samples.copyOf(minSamples)
    }
}
