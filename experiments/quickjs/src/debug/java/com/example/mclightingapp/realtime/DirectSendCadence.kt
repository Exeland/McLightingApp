package com.example.mclightingapp.realtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class DirectSendCadence(rate: Int, startNs: Long) {
    private val intervalNs = 1_000_000_000L / rate
    var deadlineNs = startNs
        private set

    fun due(nowNs: Long): Boolean {
        if (nowNs < deadlineNs) return false
        deadlineNs += ((nowNs - deadlineNs) / intervalNs + 1) * intervalNs
        return true
    }
}

internal data class DirectSnapshot(val readyNs: Long, val packet: ByteArray) {
    fun isFresh(nowNs: Long, timeoutNs: Long) = nowNs - readyNs in 0 until timeoutNs
}

internal fun writeDirectSequence(packet: ByteArray, sequence: Long) {
    require(sequence in 1..0xffffffffL)
    for (index in 0..3) packet[4 + index] = (sequence ushr (8 * index)).toByte()
}

internal class DirectSendGaps {
    private val bins = IntArray(2501)
    private var count = 0L
    private var max = 0L

    fun add(ms: Long) {
        bins[ms.coerceIn(0, bins.lastIndex.toLong()).toInt()]++
        count++
        max = maxOf(max, ms)
    }

    private fun percentile(percent: Int): Long {
        if (count == 0L) return 0
        val rank = (count * percent + 99) / 100
        var accumulated = 0L
        for (index in bins.indices) {
            accumulated += bins[index]
            if (accumulated >= rank) return if (index == bins.lastIndex) max else index.toLong()
        }
        return max
    }

    fun summary() = "samples=$count maxGapMs=$max p95Ms=${percentile(95)} p99Ms=${percentile(99)}"
}
internal suspend fun runDirectSender(
    rate: Int, clockNs: () -> Long, latest: () -> DirectSnapshot?, lastPcmMs: () -> Long?,
    terminal: () -> String?, waiting: (Boolean) -> Unit, timedOut: (Boolean, Long) -> Unit,
    send: (ByteArray, Long) -> Unit
): String {
    val startedNs = clockNs()
    val cadence = DirectSendCadence(rate, startedNs)
    val timeoutNs = DIRECT_PCM_TIMEOUT_MS * 1_000_000
    var lastSnapshotNs = startedNs
    var sequence = 0L
    var previous: DirectSnapshot? = null
    var packet = ByteArray(0)
    while (true) {
        currentCoroutineContext().ensureActive()
        terminal()?.let { return it }
        val nowNs = clockNs()
        val waitNs = cadence.deadlineNs - nowNs
        if (waitNs > 0) {
            waiting(true)
            delay((waitNs + 999_999) / 1_000_000)
            waiting(false)
            continue
        }
        cadence.due(nowNs)
        val snapshot = latest()
        if (snapshot != null) lastSnapshotNs = snapshot.readyNs
        val pcmAge = lastPcmMs()?.let { nowNs / 1_000_000 - it }
        val producerStale = pcmAge == null || pcmAge >= DIRECT_PCM_TIMEOUT_MS
        if (producerStale || nowNs - lastSnapshotNs >= timeoutNs) {
            timedOut(producerStale, if (producerStale) pcmAge?.times(1_000_000) ?: -1 else nowNs - lastSnapshotNs)
            return "PCM timeout"
        }
        if (snapshot == null || !snapshot.isFresh(nowNs, timeoutNs)) continue
        if (sequence == 0xffffffffL) return "Sequence exhausted"
        if (snapshot !== previous) {
            packet = snapshot.packet.copyOf()
            previous = snapshot
        }
        writeDirectSequence(packet, ++sequence)
        send(packet, sequence)
    }
}