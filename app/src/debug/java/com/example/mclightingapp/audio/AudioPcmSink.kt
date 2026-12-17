package com.example.mclightingapp.audio

internal const val CAPTURE_ONLY_EXTRA = "com.example.mclightingapp.audio.CAPTURE_ONLY"

internal interface AudioPcmSink : AutoCloseable {
    val usesCaptureClock: Boolean get() = false
    fun captureReadStarted() = Unit
    fun captureReadFinished(result: Int) = Unit
    fun projectionStopped() = Unit
    fun captureEnded(reason: String?, watchdogAgeNs: Long = -1, watchdogLimitNs: Long = -1) = Unit
    fun requestStop() = Unit
    fun offer(samples: ShortArray)
    fun offerCaptured(samples: ShortArray, position: Long, endNanos: Long) = offer(samples)

    interface Factory {
        fun createAudioPcmSink(): AudioPcmSink
    }
}
