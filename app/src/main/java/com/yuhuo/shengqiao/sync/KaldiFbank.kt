package com.yuhuo.shengqiao.sync

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin Kaldi-compatible 80-dim Log-Mel Fbank extractor matching sherpa-onnx / 3D-Speaker CAM++.
 * Defaults: 16 kHz, 25 ms window (400 samples), 10 ms shift (160 samples), FFT 512,
 * Povey window, DC removal, pre-emphasis 0.97, 80 Mel bins [20 Hz, 7600 Hz], global mean normalization.
 */
internal object KaldiFbank {
    const val SAMPLE_RATE = 16000
    const val NUM_BINS = 80
    private const val FRAME_LENGTH = 400
    private const val FRAME_SHIFT = 160
    private const val FFT_SIZE = 512
    private const val HALF_FFT = FFT_SIZE / 2 + 1
    private const val LOW_FREQ = 20.0
    private const val HIGH_FREQ = 7600.0
    private const val PREEMPH = 0.97
    private const val EPS = 1.1920929e-7 // Float.EPSILON matching kaldi-native-fbank

    private val poveyWindow = DoubleArray(FRAME_LENGTH) { n ->
        (0.5 - 0.5 * cos(2.0 * PI * n / (FRAME_LENGTH - 1))).pow(0.85)
    }

    private data class MelBin(val startBin: Int, val weights: DoubleArray)

    private val melBins: Array<MelBin> = buildMelFilterbank()

    private fun hzToMel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)

    private fun buildMelFilterbank(): Array<MelBin> {
        val melLow = hzToMel(LOW_FREQ)
        val melHigh = hzToMel(HIGH_FREQ)
        val melDelta = (melHigh - melLow) / (NUM_BINS + 1)
        val fftBinWidth = SAMPLE_RATE.toDouble() / FFT_SIZE

        return Array(NUM_BINS) { bin ->
            val leftMel = melLow + bin * melDelta
            val centerMel = melLow + (bin + 1) * melDelta
            val rightMel = melLow + (bin + 2) * melDelta
            var first = -1
            var last = -1
            val raw = DoubleArray(HALF_FFT)
            for (k in 0 until HALF_FFT) {
                val mel = hzToMel(k * fftBinWidth)
                val up = (mel - leftMel) / (centerMel - leftMel)
                val down = (rightMel - mel) / (rightMel - centerMel)
                val w = minOf(up, down)
                if (w > 0.0) {
                    if (first < 0) first = k
                    last = k
                    raw[k] = w
                }
            }
            if (first < 0) MelBin(0, DoubleArray(0))
            else MelBin(first, raw.copyOfRange(first, last + 1))
        }
    }

    /** Returns (numFrames, flatFeatures[numFrames * 80]). Returns (0, empty) when audio is too short. */
    fun compute(samples: FloatArray, globalMeanNorm: Boolean = true): Pair<Int, FloatArray> {
        if (samples.size < FRAME_LENGTH) return 0 to FloatArray(0)
        val numFrames = 1 + (samples.size - FRAME_LENGTH) / FRAME_SHIFT
        val features = FloatArray(numFrames * NUM_BINS)
        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val power = DoubleArray(HALF_FFT)

        for (frame in 0 until numFrames) {
            val offset = frame * FRAME_SHIFT
            var mean = 0.0
            for (i in 0 until FRAME_LENGTH) mean += samples[offset + i].toDouble()
            mean /= FRAME_LENGTH

            // Kaldi frame extraction: remove DC offset -> pre-emphasis -> Povey window -> zero-pad to 512.
            var prev = samples[offset].toDouble() - mean
            real[0] = (prev - PREEMPH * prev) * poveyWindow[0]
            for (i in 1 until FRAME_LENGTH) {
                val cur = samples[offset + i].toDouble() - mean
                real[i] = (cur - PREEMPH * prev) * poveyWindow[i]
                prev = cur
            }
            for (i in FRAME_LENGTH until FFT_SIZE) real[i] = 0.0
            imag.fill(0.0)

            fft512(real, imag)

            for (k in 0 until HALF_FFT) {
                power[k] = real[k] * real[k] + imag[k] * imag[k]
            }
            val rowOffset = frame * NUM_BINS
            for (b in 0 until NUM_BINS) {
                val filter = melBins[b]
                var energy = 0.0
                val weights = filter.weights
                val start = filter.startBin
                for (j in weights.indices) energy += power[start + j] * weights[j]
                features[rowOffset + b] = ln(max(energy, EPS)).toFloat()
            }
        }

        if (globalMeanNorm && numFrames > 0) {
            val means = DoubleArray(NUM_BINS)
            for (f in 0 until numFrames) {
                val row = f * NUM_BINS
                for (b in 0 until NUM_BINS) means[b] += features[row + b].toDouble()
            }
            for (b in 0 until NUM_BINS) means[b] /= numFrames
            for (f in 0 until numFrames) {
                val row = f * NUM_BINS
                for (b in 0 until NUM_BINS) features[row + b] = (features[row + b] - means[b]).toFloat()
            }
        }
        return numFrames to features
    }

    private fun fft512(real: DoubleArray, imag: DoubleArray) {
        val n = FFT_SIZE
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = -2.0 * PI / len
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }
}
