package com.example.mclightingapp.audio

import com.example.mclightingapp.realtime.DirectSnapshot
import com.google.gson.JsonObject
import kotlin.math.*

internal class DirectPcmProcessor(
    options: JsonObject,
    token: ByteArray?,
    private val clear: () -> Unit,
    private val publish: (DirectSnapshot) -> Unit,
    private val http: com.example.mclightingapp.realtime.RealtimeSnapshotSink? = null,
    private val metrics: ((PcmSpectrum) -> Unit)? = null,
    private val atagVersion: Int = 2
) {
    private val spectrum = PcmSpectrum()
    private val samples = FloatArray(PcmSpectrum.SIZE)
    private val token = token?.copyOf()?.also { require(it.size == 16) }
    private var mask = 7
    private val bandMode = options["colorMode"]?.asString == "bands"
    private var sensitivity = 1.0
    private var minBrightness = 0
    private var maxBrightness = 255
    private var minSpeed = 0
    private var maxSpeed = 255
    private var attack = 35.0
    private var release = 200.0
    private var speedTime = 120.0
    private var colorTime = 150.0
    private var peakMix = 0.25
    private var silenceDb = -65.0
    private var minHz = 50.0
    private var maxHz = 8000.0
    private var maxAge = 250.0
    private var length = 0
    private var previousSequence = 0L
    private var previousReady = Double.NaN
    private var previousSession: String? = null
    private var lastTime = Double.NaN
    private var level = 0.0
    private var motion = 0.0
    private var hue = Double.NaN
    private val bandMix = DoubleArray(3)
    private val bandEnergy = DoubleArray(3)
    private var haveMix = false

    init { configure(options) }

    fun configure(options: JsonObject) {
        mask = options["mask"]?.asInt ?: mask
        require(mask in (if (token == null) 0 else 1)..7)
        sensitivity = options.number("sensitivity", sensitivity)
        minBrightness = options.limit("minBrightness", minBrightness)
        maxBrightness = options.limit("maxBrightness", maxBrightness)
        minSpeed = options.limit("minSpeed", minSpeed)
        maxSpeed = options.limit("maxSpeed", maxSpeed)
        attack = options.number("attackMs", attack)
        release = options.number("releaseMs", release)
        speedTime = options.number("speedMs", speedTime)
        colorTime = options.number("colorMs", colorTime)
        peakMix = options.number("peakMix", peakMix)
        silenceDb = options.number("silenceDbfs", silenceDb)
        minHz = options.number("minHz", minHz)
        maxHz = options.number("maxHz", maxHz)
        maxAge = options.number("maxAgeMs", maxAge)
        require(minBrightness <= maxBrightness && minSpeed <= maxSpeed)
        require(sensitivity >= 0 && attack >= 0 && release >= 0 && speedTime >= 0 && colorTime >= 0)
        require(peakMix in 0.0..1.0 && silenceDb <= 0 && minHz > 0 && maxHz > minHz && maxAge > 0)
    }

    fun accept(pcm: ShortArray, session: String, sequence: Long, readyMs: Double, nowMs: () -> Double) {
        require(pcm.size == 960)
        if ((token != null || http != null) && nowMs() - readyMs >= 250) {
            reset()
            previousSession = null
            previousReady = Double.NaN
            return
        }
        if (session != previousSession || sequence != previousSequence + 1 || (token != null || http != null) && readyMs - previousReady >= 250) reset()
        previousSession = session
        previousSequence = sequence
        previousReady = readyMs
        val needed = PcmSpectrum.SIZE - length
        for (i in pcm.indices) {
            samples[length++] = pcm[i] / 32768f
            if (length == PcmSpectrum.SIZE) {
                spectrum.analyze(samples)
                metrics?.invoke(spectrum)
                val time = readyMs - (pcm.size - needed) / 48.0
                val now = nowMs()
                if (time >= 0 && now >= time && now - time < maxAge &&
                    (lastTime.isNaN() || time > lastTime)) {
                    if (token != null || http != null) modulate(time, readyMs)
                } else if (http != null) {
                    clear()
                }
                samples.copyInto(samples, 0, PcmSpectrum.HOP, PcmSpectrum.SIZE)
                length = PcmSpectrum.HOP
            }
        }
    }

    private fun reset() {
        length = 0
        lastTime = Double.NaN
        level = 0.0
        motion = 0.0
        hue = Double.NaN
        haveMix = false
        clear()
    }

    private fun modulate(time: Double, readyMs: Double) {
        val first = lastTime.isNaN()
        val elapsed = if (first) 0.0 else time - lastTime
        val silent = spectrum.rmsDb <= silenceDb
        val intensity = if (silent) 0.0 else (10.0.pow(spectrum.rmsDb / 20) * sensitivity).coerceIn(0.0, 1.0)
        val peak = if (silent) 0.0 else (10.0.pow(spectrum.peakDb / 20) * sensitivity).coerceIn(0.0, 1.0)
        val target = intensity + (peak - intensity) * peakMix
        level = if (first) target else blend(level, target, elapsed, if (target > level) attack else release)
        motion = if (first) intensity else blend(motion, intensity, elapsed, speedTime)
        if ((http != null || mask and 4 != 0) && !silent) {
            if (bandMode) updateBands(elapsed) else if (spectrum.dominantBin != 0) {
                val hz = spectrum.dominantBin * PcmSpectrum.BIN_HZ
                val mapped = 300 * ((ln(hz) - ln(minHz)) / (ln(maxHz) - ln(minHz))).coerceIn(0.0, 1.0)
                hue = if (hue.isNaN()) mapped else blend(hue, mapped, elapsed, colorTime)
            }
        }
        lastTime = time

        if (http != null) {
            val h = if (hue.isNaN()) 0.0 else hue
            if (mask == 0) clear() else http.publish(mask,
                jsRound(minSpeed + motion * (maxSpeed - minSpeed)).toInt() and 255,
                jsRound(minBrightness + level * (maxBrightness - minBrightness)).toInt() and 255,
                hsvChannel(h, 5).toInt() and 255, hsvChannel(h, 3).toInt() and 255,
                hsvChannel(h, 1).toInt() and 255, true)
            return
        }
        val packet = ByteArray(24 + (if (mask and 1 != 0) 3 else 0) +
            (if (mask and 2 != 0) 3 else 0) + (if (mask and 4 != 0) 5 else 0))
        packet[0] = 0x4d
        packet[1] = 0x4c
        if (atagVersion == 3) {
            com.example.mclightingapp.realtime.writeAtagV3Header(packet, checkNotNull(token), 1)
        } else {
            packet[2] = 2
            packet[4] = 1
            checkNotNull(token).copyInto(packet, 8)
        }
        var index = 24
        if (mask and 1 != 0) {
            packet[index++] = 1
            packet[index++] = 1
            packet[index++] = jsRound(minSpeed + motion * (maxSpeed - minSpeed))
        }
        if (mask and 2 != 0) {
            packet[index++] = 2
            packet[index++] = 1
            packet[index++] = jsRound(minBrightness + level * (maxBrightness - minBrightness))
        }
        if (mask and 4 != 0) {
            packet[index++] = 3
            packet[index++] = 3
            if (bandMode && haveMix) {
                val scale = 255 / maxOf(bandMix[0], bandMix[1], bandMix[2])
                for (i in 0..2) packet[index++] = jsRound(bandMix[i] * scale)
            } else {
                val h = if (hue.isNaN()) 0.0 else hue
                packet[index++] = hsvChannel(h, 5)
                packet[index++] = hsvChannel(h, 3)
                packet[index] = hsvChannel(h, 1)
            }
        }
        publish(DirectSnapshot((readyMs * 1e6).toLong(), packet))
    }

    private fun updateBands(elapsed: Double) {
        var total = 0.0
        for (band in 0..2) {
            var sum = 0.0
            for (bin in edges[band] until edges[band + 1]) sum += 10.0.pow(spectrum.spectrumDb[bin] / 10)
            bandEnergy[band] = sum
            total += sum
        }
        if (!total.isFinite() || total <= 0) return
        for (band in 0..2) {
            val target = bandEnergy[band] / total
            bandMix[band] = if (haveMix) blend(bandMix[band], target, elapsed, colorTime) else target
        }
        haveMix = true
    }

    companion object {
        private val edges = intArrayOf(50, 250, 2000, 8000).map { ceil(it / PcmSpectrum.BIN_HZ).toInt() }
        private fun blend(from: Double, to: Double, elapsed: Double, time: Double): Double =
            if (time == 0.0) to else from + (to - from) * -expm1(-elapsed / time)
        private fun jsRound(value: Double) = floor(value + 0.5).toInt().toByte()
        private fun hsvChannel(hue: Double, offset: Int): Byte {
            val sector = (offset + hue / 60) % 6
            return jsRound(255 * (1 - max(0.0, minOf(sector, 4 - sector, 1.0))))
        }
        private fun JsonObject.number(name: String, fallback: Double): Double =
            (get(name)?.asDouble ?: fallback).also { require(it.isFinite()) }
        private fun JsonObject.limit(name: String, fallback: Int): Int =
            number(name, fallback.toDouble()).also { require(it in 0.0..255.0 && floor(it) == it) }.toInt()
    }
}
