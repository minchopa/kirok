package io.github.stopthinkingman.kirok.worker

import android.content.Context
import io.github.stopthinkingman.kirok.network.stt.ondevice.AudioStreamDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.log10

/**
 * Is a recording under [BELOW_MS] silent? Measured on the phone before anything is sent. When in doubt the answer is no:
 * it is silent only when not even its loudest 30 ms reach [LIMIT_DB].
 *
 * The limit: Android asks devices to record 90 dB SPL at about -22 dBFS. Soft speech across a room (45-50 dB SPL) is then
 * at about -62 to -67 dBFS on average and higher at its loudest, a quiet room (30 dB SPL) at about -82.
 */
object SilenceCheck {
    const val REASON = "말소리 없음"
    const val BELOW_MS = 10_000L
    const val LIMIT_DB = -70.0
    private const val RATE = 16_000
    private const val FRAME = RATE * 30 / 1000
    private const val TIME_LIMIT_MS = 20_000L

    /** Null: could not be measured. */
    suspend fun silent(context: Context, uri: String, durationMs: Long): Boolean? = try {
        withTimeoutOrNull(TIME_LIMIT_MS) {
            val m = Meter()
            AudioStreamDecoder(context).decode(uri) { chunk ->
                m.add(chunk)
                check(m.heardMs < 2 * BELOW_MS) { "longer than it said" }
            }
            m.silent(durationMs)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** 16 kHz mono samples in, the level of the loudest 30 ms out. */
    class Meter {
        private val frame = FloatArray(FRAME)
        private var filled = 0
        private var count = 0L
        private var loudest = 0.0
        private var broken = false

        val heardMs: Long get() = count * 1000 / RATE
        val loudestDb: Double get() = 10 * log10(loudest.coerceAtLeast(1e-20))

        fun add(samples: FloatArray) {
            for (s in samples) {
                if (!s.isFinite()) broken = true
                frame[filled++] = s
                if (filled == FRAME) close()
            }
            count += samples.size
        }

        /** Null when less was heard than [durationMs] promised: what is missing may be the speech. */
        fun silent(durationMs: Long): Boolean? {
            if (filled >= FRAME / 3) close()
            if (broken || count < FRAME || heardMs < durationMs * 8 / 10) return null
            return loudestDb < LIMIT_DB
        }

        /** Without a constant offset, which some microphones have and nobody hears. */
        private fun close() {
            var sum = 0.0
            for (i in 0 until filled) sum += frame[i]
            val mean = sum / filled
            var power = 0.0
            for (i in 0 until filled) power += (frame[i] - mean) * (frame[i] - mean)
            loudest = maxOf(loudest, power / filled)
            filled = 0
        }
    }
}
