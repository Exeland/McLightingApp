package com.example.mclightingapp.audio

import kotlin.math.*

/** A session-owned FFT. Returned measurements are valid until the next window. */
internal class PcmSpectrum {
    val spectrumDb = DoubleArray(SIZE / 2 + 1)
    var rmsDb = Double.NEGATIVE_INFINITY
        private set
    var peakDb = Double.NEGATIVE_INFINITY
        private set
    var dominantBin = 0
        private set
    private val real = DoubleArray(SIZE)
    private val imaginary = DoubleArray(SIZE)

    fun analyze(samples: FloatArray) {
        require(samples.size == SIZE)
        var squares = 0.0
        var peak = 0.0
        var hasAc = false
        for (i in 0 until SIZE) {
            val value = samples[i].toDouble()
            squares += value * value
            peak = max(peak, abs(value))
            hasAc = hasAc || samples[i] != samples[0]
            real[reversed[i]] = value * window[i]
        }
        imaginary.fill(0.0)
        var width = 2
        while (width <= SIZE) {
            val half = width / 2
            val stride = SIZE / width
            for (k in 0 until half) {
                val c = cosine[k * stride]
                val s = sine[k * stride]
                for (i in k until SIZE step width) {
                    val j = i + half
                    val r = real[j] * c - imaginary[j] * s
                    val q = real[j] * s + imaginary[j] * c
                    real[j] = real[i] - r
                    imaginary[j] = imaginary[i] - q
                    real[i] += r
                    imaginary[i] += q
                }
            }
            width *= 2
        }
        dominantBin = 0
        var strongest = 0.0
        for (i in spectrumDb.indices) {
            val amplitude = Math.hypot(real[i], imaginary[i]) *
                (if (i == 0 || i == SIZE / 2) 1 else 2) / windowSum
            spectrumDb[i] = 20 * log10(amplitude)
            if (hasAc && i != 0 && (dominantBin == 0 || amplitude > strongest)) {
                strongest = amplitude
                dominantBin = i
            }
        }
        rmsDb = 20 * log10(sqrt(squares / SIZE))
        peakDb = 20 * log10(peak)
    }

    companion object {
        const val SIZE = 2048
        const val HOP = SIZE / 2
        const val BIN_HZ = 48_000.0 / SIZE
        private val window = DoubleArray(SIZE) { (1 - cos(2 * PI * it / (SIZE - 1))) / 2 }
        private val windowSum = window.sum()
        private val cosine = DoubleArray(SIZE / 2) { cos(-2 * PI * it / SIZE) }
        private val sine = DoubleArray(SIZE / 2) { sin(-2 * PI * it / SIZE) }
        private val reversed = IntArray(SIZE) { Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(SIZE)) }
    }
}
