package io.github.stopthinkingman.kirok.recorder

/**
 * Hands the microphone's PCM16 to the encoder. When the encoder has no room, what it has made is taken out in between
 * and it is asked again. Only after [WAIT_MS] is the rest given up, and counted. [encodedSamples] is what went in, so
 * positions stay positions in the file.
 */
internal class PcmFeeder(private val now: () -> Long) {
    interface Encoder {
        /** Queues what one free input buffer takes of [len] bytes at [off] and returns that; 0: none came free. */
        fun offer(pcm: ByteArray, off: Int, len: Int, ptsUs: Long): Int
        /** Queues the end of the stream; false: no buffer came free. */
        fun offerEnd(ptsUs: Long): Boolean
        /** Takes out what is ready. */
        fun drain()
    }

    @Volatile var encodedSamples = 0L
        private set
    var droppedSamples = 0L
        private set
    /** [encodedSamples] where the first piece is missing. */
    var firstGapAt = 0L
        private set
    private var stuck = false

    private val ptsUs get() = encodedSamples * 1_000_000L / Adts.SAMPLE_RATE

    fun feed(encoder: Encoder, pcm: ByteArray, n: Int) {
        // While it stays stuck, one try per piece: waiting longer would lose sound in the microphone's buffer, uncounted.
        val until = now() + if (stuck) 0 else WAIT_MS
        var off = 0
        while (off < n) {
            val taken = encoder.offer(pcm, off, n - off, ptsUs)
            if (taken > 0) {
                encodedSamples += taken / 2
                off += taken
                stuck = false
                continue
            }
            encoder.drain()
            if (now() >= until) {
                if (droppedSamples == 0L) firstGapAt = encodedSamples
                droppedSamples += (n - off) / 2
                stuck = true
                return
            }
        }
    }

    fun end(encoder: Encoder) {
        val until = now() + END_WAIT_MS
        while (!encoder.offerEnd(ptsUs)) {
            encoder.drain()
            if (now() >= until) return
        }
    }

    companion object {
        /** Less than what [MIC_BUFFER_BYTES] holds, so that nothing is lost while waiting. */
        const val WAIT_MS = 500L
        const val END_WAIT_MS = 3_000L
        /** One second of mono PCM16. */
        const val MIC_BUFFER_BYTES = Adts.SAMPLE_RATE * 2
    }
}
