package com.example.mclightingapp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

suspend fun <T> firmwareProbe(block: suspend () -> T): T? =
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

suspend fun awaitFirmwareBoot(
    firmware: EmbeddedFirmware,
    read: suspend () -> InstalledFirmware?,
    pause: suspend () -> Unit = { delay(3000) },
    timeout: Long = 120_000
): Boolean = withTimeoutOrNull(timeout) {
    var matched = false
    while (!matched) {
        pause()
        matched = firmware.confirmed(firmwareProbe { read() })
    }
    true
} ?: false
