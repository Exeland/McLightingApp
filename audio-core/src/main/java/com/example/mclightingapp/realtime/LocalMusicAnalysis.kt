package com.example.mclightingapp.realtime

import com.example.mclightingapp.audio.PcmSpectrum
import kotlin.math.*

internal data class LocalMusicFrame(
    val timeMs: Double, val intensity: Double, val silent: Boolean,
    val dominantHz: Double?, val accentStrength: Double
)

/** Port of the Lab's existing spectral-flux detector. Owned by the DSP worker. */
internal class LocalMusicAnalysis {
    private val previousEnergy = DoubleArray(3)
    private val energy = DoubleArray(3)
    private var previousTime = Double.NEGATIVE_INFINITY
    private var previousIntensity = 0.0
    private var background = 0.0
    private var lastAccent = Double.NEGATIVE_INFINITY

    fun reset() {
        previousTime = Double.NEGATIVE_INFINITY
        background = 0.0
        lastAccent = Double.NEGATIVE_INFINITY
    }

    fun update(rmsDb: Double, spectrum: DoubleArray, dominantHz: Double?, timeMs: Double,
        silenceDb: Double = -65.0, sensitivity: Double = 1.0, accentIntervalMs: Int = 180
    ): LocalMusicFrame? {
        if (!timeMs.isFinite() || timeMs <= previousTime) return null
        val silent = rmsDb <= silenceDb
        val intensity = if (silent) 0.0 else min(1.0, 10.0.pow(rmsDb / 20))
        energy.fill(0.0)
        for (bin in 1 until spectrum.size) {
            val hz = bin * PcmSpectrum.BIN_HZ
            if (hz > 8000) break
            val band = when {
                hz <= 180 -> 0
                hz <= 2000 -> 1
                else -> 2
            }
            energy[band] += 10.0.pow(spectrum[bin] / 10)
        }
        for (band in energy.indices) energy[band] = sqrt(energy[band])
        var strength = 0.0
        if (previousTime.isFinite()) {
            val flux = 1.6 * max(0.0, energy[0] - previousEnergy[0]) +
                0.6 * max(0.0, energy[1] - previousEnergy[1]) +
                0.35 * max(0.0, energy[2] - previousEnergy[2]) +
                max(0.0, intensity - previousIntensity)
            val threshold = max(0.035, background * 3)
            if (!silent && flux * sensitivity > threshold && timeMs - lastAccent >= accentIntervalMs) {
                strength = min(1.0, (flux * sensitivity - threshold) / 0.35)
                lastAccent = timeMs
            }
            background += (flux - background) * -expm1(-(timeMs - previousTime) / 350)
        }
        energy.copyInto(previousEnergy)
        previousIntensity = intensity
        previousTime = timeMs
        return LocalMusicFrame(timeMs, intensity, silent,
            dominantHz?.takeIf { !silent && it.isFinite() && it > 0 }, strength)
    }
}
