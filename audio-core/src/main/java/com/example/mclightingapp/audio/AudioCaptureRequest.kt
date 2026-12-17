package com.example.mclightingapp.audio

import android.app.Activity
import android.content.Intent

/** Shared launch parameters used by the app, Lab, and the capture service. */
object AudioCaptureRequest {
    const val SOURCE = "source"
    const val SIGNAL = "signal"
    const val MODULATE = "modulate"
    const val DIRECT = "directUdp"
    const val LOCAL = "localModulation"
    const val UDP = "udpModulation"
    const val RATE = "rate"
    const val DEVICE_ID = "realtimeDeviceId"
    const val ADDRESS = "realtimeAddress"
    const val PASSWORD = "password"
    const val DIRECT_IDS = "directIds"
    const val DIRECT_BROADCAST = "directBroadcast"
    const val DIRECT_HOSTS = "directHosts"
    const val DIRECT_SETTINGS = "directSettings"
    const val UDP_SETTINGS = "udpSettings"
    const val SAVED_TARGETS = "savedTargets"

    const val TONE = 1
    const val MICROPHONE = 2
    const val PLAYBACK = 3

    private const val RESULT = "result"
    private const val PROJECTION = "projection"

    fun withProjection(request: Intent, result: Int, data: Intent?): Intent? =
        authorizedProjection(request.getIntExtra(SOURCE, 0), result, data)?.let {
            request.putExtra(RESULT, result).putExtra(PROJECTION, it)
        }

    @Suppress("DEPRECATION")
    fun projectionGrant(request: Intent): Intent? = authorizedProjection(
        request.getIntExtra(SOURCE, 0), request.getIntExtra(RESULT, Activity.RESULT_CANCELED),
        request.getParcelableExtra<Intent>(PROJECTION)
    )

    internal fun <T> authorizedProjection(source: Int, result: Int, data: T?): T? =
        data.takeIf { source == PLAYBACK && result == Activity.RESULT_OK }
}
