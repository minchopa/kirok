package io.github.stopthinkingman.kirok.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Kaldi-compatible 80-bin log-mel filterbank, matching kaldi-native-fbank's defaults used by
 * sherpa-onnx speaker models: 16 kHz, 25 ms / 10 ms, snip_edges=false, povey window, preemphasis
 * 0.97, DC removal, power spectrum, HTK mel scale, low 20 Hz / high (Nyquist - 400 Hz).
 *
 * Input samples are consumed as given, like kaldi-native-fbank. Silero/3D-Speaker models pass
 * waveform values in [-1, 1]; WeSpeaker models scale samples by 32768 before calling this class
 * (mirroring sherpa-onnx's normalize_samples metadata flag).
 */
object Fbank {
    const val SAMPLE_RATE = 16000
    const val NUM_BINS = 80
    const val FRAME_LENGTH = 400
    const val FRAME_SHIFT = 160
    const val PADDED_LENGTH = 512

    private const val LOW_FREQ = 20.0f
    private const val HIGH_FREQ = -400.0f
    private const val PREEMPH = 0.97f
    private val EPS = Math.ulp(1.0f)

    private val window: FloatArray = FloatArray(FRAME_LENGTH) { i ->
        val a = 2.0 * PI / (FRAME_LENGTH - 1)
        (0.5 - 0.5 * cos(a * i)).pow(0.85).toFloat()
    }

    private class MelBin(val first: Int, val weights: FloatArray)

    private fun melScale(freq: Float): Float =
        (1127.0 * ln(1.0 + freq / 700.0)).toFloat()

    private val melBins: Array<MelBin> = run {
        val nyquist = 0.5f * SAMPLE_RATE
        val highFreq = if (HIGH_FREQ > 0f) HIGH_FREQ else nyquist + HIGH_FREQ
        val fftBinWidth = SAMPLE_RATE.toFloat() / PADDED_LENGTH
        val numFftBins = PADDED_LENGTH / 2
        val melLow = melScale(LOW_FREQ)
        val melHigh = melScale(highFreq)
        val delta = (melHigh - melLow) / (NUM_BINS + 1)
        Array(NUM_BINS) { bin ->
            val left = melLow + bin * delta
            val center = melLow + (bin + 1) * delta
            val right = melLow + (bin + 2) * delta
            var first = -1
            val weights = ArrayList<Float>()
            for (i in 0 until numFftBins) {
                val freq = fftBinWidth * i
                val mel = melScale(freq)
                if (mel > left && mel < right) {
                    val weight = if (mel <= center) {
                        (mel - left) / (center - left)
                    } else {
                        (right - mel) / (right - center)
                    }
                    if (first == -1) first = i
                    weights.add(weight)
                }
            }
            if (first == -1) {
                MelBin(0, FloatArray(0))
            } else {
                MelBin(first, weights.toFloatArray())
            }
        }
    }

    /** Raw log-mel features, shape [frames][NUM_BINS]. */
    fun compute(samples: FloatArray): Array<FloatArray> {
        if (samples.isEmpty()) return emptyArray()
        val numFrames = (samples.size + FRAME_SHIFT / 2) / FRAME_SHIFT
        val padded = FloatArray(PADDED_LENGTH)
        val power = FloatArray(PADDED_LENGTH / 2)
        val out = Array(numFrames) { FloatArray(NUM_BINS) }
        for (frame in 0 until numFrames) {
            val start = FRAME_SHIFT * frame + FRAME_SHIFT / 2 - FRAME_LENGTH / 2
            for (s in 0 until FRAME_LENGTH) {
                var index = start + s
                while (index < 0 || index >= samples.size) {
                    index = if (index < 0) -index - 1 else 2 * samples.size - 1 - index
                }
                padded[s] = samples[index]
            }
            java.util.Arrays.fill(padded, FRAME_LENGTH, PADDED_LENGTH, 0f)
            var sum = 0f
            for (i in 0 until FRAME_LENGTH) sum += padded[i]
            val mean = sum / FRAME_LENGTH
            for (i in 0 until FRAME_LENGTH) padded[i] -= mean
            for (i in FRAME_LENGTH - 1 downTo 1) padded[i] -= PREEMPH * padded[i - 1]
            padded[0] -= PREEMPH * padded[0]
            for (i in 0 until FRAME_LENGTH) padded[i] *= window[i]
            rfftPower(padded, power)
            val feature = out[frame]
            for (b in 0 until NUM_BINS) {
                val melBin = melBins[b]
                var energy = 0f
                for (k in melBin.weights.indices) {
                    energy += melBin.weights[k] * power[melBin.first + k]
                }
                feature[b] = ln(max(energy, EPS).toDouble()).toFloat()
            }
        }
        return out
    }

    /** Utterance-level cepstral mean normalization (per-bin mean over all frames). */
    fun applyCmn(features: Array<FloatArray>): Array<FloatArray> {
        if (features.isEmpty()) return features
        val bins = features[0].size
        val mean = DoubleArray(bins)
        for (row in features) {
            for (b in 0 until bins) mean[b] += row[b]
        }
        for (b in 0 until bins) mean[b] /= features.size
        return Array(features.size) { f ->
            FloatArray(bins) { b -> (features[f][b] - mean[b]).toFloat() }
        }
    }

    private fun rfftPower(frame: FloatArray, out: FloatArray) {
        val n = frame.size
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until n) re[i] = frame[i].toDouble()
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val vR = re[b] * wR - im[b] * wI
                    val vI = re[b] * wI + im[b] * wR
                    val uR = re[a]
                    val uI = im[a]
                    re[a] = uR + vR
                    im[a] = uI + vI
                    re[b] = uR - vR
                    im[b] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
        out[0] = (re[0] * re[0]).toFloat()
        for (k in 1 until out.size) {
            out[k] = (re[k] * re[k] + im[k] * im[k]).toFloat()
        }
    }
}
