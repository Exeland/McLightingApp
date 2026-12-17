package com.example.mclightingapp.realtime

import com.example.mclightingapp.audio.PcmSpectrum

internal class LocalGeneratorPcm(private val state: LocalGeneratorState) {
    private val spectrum = PcmSpectrum()
    private val pcm = FloatArray(PcmSpectrum.SIZE)
    private val music = LocalMusicAnalysis()
    private var length = 0
    private var previousSession: String? = null
    private var previousSequence = 0L
    private var previousEnd = 0L
    private var previousReady = 0.0
    private var anchor = 0.0
    private var blocks = 0
    private var windows = 0
    private var accents = 0

    fun accept(samples: ShortArray, session: String, sequence: Long, position: Long,
        ready: Double, captureEnd: Double, now: Double) {
        if (samples.isEmpty() || now - ready >= 250 ||
            session == previousSession && sequence <= previousSequence) return
        if (session != previousSession || sequence != previousSequence + 1 ||
            position != previousEnd || ready - previousReady >= 250) {
            length = 0
            music.reset()
            state.discontinuity()
            anchor = captureEnd - (position + samples.size) / 48.0
        }
        previousSession = session
        previousSequence = sequence
        previousEnd = position + samples.size
        previousReady = ready
        blocks++
        state.advance(now, pcm = true)
        for (i in samples.indices) {
            pcm[length++] = samples[i] / 32768f
            if (length == pcm.size) {
                windows++
                spectrum.analyze(pcm)
                val frame = state.music(music, spectrum, minOf(now, anchor + (position + i + 1) / 48.0), now)
                if (frame != null && frame.accentStrength > 0) accents++
                pcm.copyInto(pcm, 0, PcmSpectrum.HOP, PcmSpectrum.SIZE)
                length = PcmSpectrum.HOP
            }
        }
    }

    fun summary() = "PCM $blocks, FFT $windows, accents $accents"
}
