package com.example.mclightingapp.audio

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray

internal enum class PcmStage {
    ReadStart, ReadEnd, FullPcm, Enqueued, Dequeued, EvalStart, EvalEnd, Fft, UdpSent, ProjectionStop,
    UdpDelayStart, UdpWake, UdpTickStart, UdpTickEnd, UdpPacketReady,
    UdpRouteStart, UdpRouteEnd, UdpSocketEnter, UdpSocketExit
}

/** Fixed-size telemetry with a single writer per timestamp and no I/O on the PCM path. */
internal class PcmTimeline(private val elapsedNs: () -> Long, private val uptimeMs: () -> Long) {
    private val stages = PcmStage.entries
    private val times = AtomicLongArray(stages.size)
    private val terminal = AtomicInteger()
    @Volatile private var readResult: Int? = null
    @Volatile private var maxPcmGapNs = 0L
    @Volatile private var queueDepthAtEnqueue = 0
    @Volatile private var queueDepthAtDequeue = 0
    @Volatile private var dropped = 0L

    @Volatile private var lastPcmUptimeMs = 0L

    private val startElapsedNs = elapsedNs()
    private val startUptimeMs = uptimeMs()

    fun mark(stage: PcmStage) {
        times.set(stage.ordinal, elapsedNs())
    }

    fun readFinished(result: Int) {
        readResult = result
        mark(PcmStage.ReadEnd)
    }

    fun pcm() {
        val now = elapsedNs()
        lastPcmUptimeMs = uptimeMs()
        val previous = times.getAndSet(PcmStage.FullPcm.ordinal, now)
        if (previous != 0L) maxPcmGapNs = maxOf(maxPcmGapNs, now - previous)
    }

    fun queueUpdate(enqueued: Boolean, depth: Int, lost: Long) {
        queueDepthAtEnqueue = depth
        dropped = lost
        if (enqueued) mark(PcmStage.Enqueued)
    }

    fun dequeued(depth: Int) {
        queueDepthAtDequeue = depth
        mark(PcmStage.Dequeued)
    }

    /** The first terminal event wins. A normal stop suppresses errors from cleanup. */
    fun finish(reason: String?, watchdog: String?, ageNs: Long, limitNs: Long): Map<String, Any>? {
        if (!terminal.compareAndSet(0, 1) || reason == null) return null
        val now = elapsedNs()
        return buildMap {
            put("reason", reason)
            put("elapsedNs", now)
            put("uptimeMs", uptimeMs())
            put("startElapsedNs", startElapsedNs)
            put("startUptimeMs", startUptimeMs)
            for (stage in stages) {
                val at = times.get(stage.ordinal)
                if (at != 0L) put("${stage.name}Ns", at)
            }
            readResult?.let { put("readResult", it) }
            put("maxPcmGapNs", maxPcmGapNs)
            put("lastPcmUptimeMs", lastPcmUptimeMs)
            put("queueDepthAtEnqueue", queueDepthAtEnqueue)
            put("queueDepthAtDequeue", queueDepthAtDequeue)
            put("dropped", dropped)
            watchdog?.let { put("watchdog", it) }
            if (ageNs >= 0) put("watchdogAgeNs", ageNs)
            if (limitNs >= 0) put("watchdogLimitNs", limitNs)
        }
    }
}
