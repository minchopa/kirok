package io.github.stopthinkingman.kirok.recorder

import java.io.InputStream
import java.io.OutputStream

/**
 * §5.3 crash tolerance: AAC-LC frames are appended as ADTS (a 7-byte header per frame), so a file cut at any point
 * is valid up to the last whole frame. Pure — unit tested on the JVM.
 */
object Adts {
    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 1
    const val BIT_RATE = 64_000
    /** AAC-LC frame = 1024 PCM samples. */
    const val SAMPLES_PER_FRAME = 1024
    const val HEADER = 7
    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    fun rateIndex(sampleRate: Int): Int = RATES.indexOf(sampleRate).also { require(it >= 0) { "rate $sampleRate" } }
    fun rateOf(index: Int): Int = RATES[index]

    /** ADTS header (MPEG-4, no CRC, AAC-LC) for a frame whose payload is [payloadLen] bytes. */
    fun header(payloadLen: Int, sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
        val len = payloadLen + HEADER
        require(len < (1 shl 13)) { "frame too large" }
        val sfi = rateIndex(sampleRate)
        val profile = 1 // AAC-LC (object type 2) − 1
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            ((profile shl 6) or (sfi shl 2) or (channels shr 2)).toByte(),
            (((channels and 3) shl 6) or (len shr 11)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    /** AudioSpecificConfig (MediaMuxer `csd-0`) for AAC-LC. */
    fun audioSpecificConfig(sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
        val sfi = rateIndex(sampleRate)
        return byteArrayOf(((2 shl 3) or (sfi shr 1)).toByte(), (((sfi and 1) shl 7) or (channels shl 3)).toByte())
    }

    data class Frame(val payload: ByteArray, val sampleRate: Int, val channels: Int)

    /**
     * Reads frames until EOF. A truncated last frame (process killed mid-write) is dropped; garbage between frames is
     * skipped by re-syncing on 0xFFF.
     */
    class Reader(input: InputStream) {
        private val ins = input.buffered(256 * 1024)

        fun next(): Frame? {
            while (true) {
                val b0 = ins.read()
                if (b0 < 0) return null
                if (b0 != 0xFF) continue
                ins.mark(16)
                val b1 = ins.read()
                if (b1 < 0) return null
                if (b1 and 0xF6 != 0xF0) { ins.reset(); continue }
                val rest = ByteArray(5)
                if (!readFully(rest)) return null
                val protectionAbsent = b1 and 1 == 1
                val sfi = (rest[0].toInt() shr 2) and 0xF
                val ch = ((rest[0].toInt() and 1) shl 2) or ((rest[1].toInt() shr 6) and 3)
                val len = ((rest[1].toInt() and 3) shl 11) or ((rest[2].toInt() and 0xFF) shl 3) or ((rest[3].toInt() and 0xFF) shr 5)
                val hdr = if (protectionAbsent) 7 else 9
                if (sfi >= RATES.size || len <= hdr) { ins.reset(); continue }
                if (!protectionAbsent && !readFully(ByteArray(2))) return null
                val payload = ByteArray(len - hdr)
                if (!readFully(payload)) return null // truncated tail
                return Frame(payload, RATES[sfi], ch)
            }
        }

        private fun readFully(b: ByteArray): Boolean {
            var off = 0
            while (off < b.size) {
                val n = ins.read(b, off, b.size - off)
                if (n < 0) return false
                off += n
            }
            return true
        }
    }

    fun write(out: OutputStream, payload: ByteArray, offset: Int = 0, length: Int = payload.size) {
        out.write(header(length))
        out.write(payload, offset, length)
    }
}

/** §5.3: positions are "where in the recorded audio", from encoded samples — pauses are not in the file. */
object RecorderClock {
    fun ms(samples: Long, sampleRate: Int = Adts.SAMPLE_RATE): Long = samples * 1000 / sampleRate
    fun frameTimeUs(frameIndex: Long, sampleRate: Int = Adts.SAMPLE_RATE): Long = frameIndex * Adts.SAMPLES_PER_FRAME * 1_000_000L / sampleRate
    fun durationMs(frames: Long, sampleRate: Int = Adts.SAMPLE_RATE): Long = frames * Adts.SAMPLES_PER_FRAME * 1000L / sampleRate
}

/** §5.2 storage limits. */
object RecorderStorage {
    const val MIN_START_BYTES = 200L * 1024 * 1024
    const val STOP_BELOW_BYTES = 50L * 1024 * 1024
    fun canStart(free: Long) = free >= MIN_START_BYTES
    /** Saving needs room for a temporary M4A and the MediaStore copy, each about as large as the recording so far. */
    fun mustStop(free: Long, partBytes: Long = 0) = free < STOP_BELOW_BYTES + 2 * partBytes
}

/** Ends a recording whose microphone keeps failing, instead of showing "녹음 중" while nothing is recorded. */
class ReadErrorLimit(private val max: Int = 100) {
    private var errors = 0
    /** [n] = result of AudioRecord.read; true once [max] reads in a row failed (about 2 s at 20 ms each). */
    fun failed(n: Int): Boolean {
        errors = if (n < 0) errors + 1 else 0
        return errors >= max
    }
}
