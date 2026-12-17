package com.example.mclightingapp

import java.util.UUID
import java.util.concurrent.TimeUnit

internal class CameraSnapshots(
    private val now: () -> Long,
    private val await: (Object, Long) -> Unit = { monitor, nanos -> TimeUnit.NANOSECONDS.timedWait(monitor, nanos) }
) {
    class Capture(val realtime: Boolean)
    private class Stream(val id: String = UUID.randomUUID().toString()) {
        var ended: Int? = null
        var missingTimestamp = false
    }
    data class Stamp(val streamId: String, val frameId: Long, val capturedAt: Long, val receivedAt: Long)
    data class Frame(val stamp: Stamp, val jpeg: ByteArray)
    data class Result(val code: Int, val frame: Frame? = null)
    data class Diagnostics(val realtime: Boolean, val supportsFresh: Boolean, val streamId: String?, val frameId: Long?)

    private val monitor = Object()
    private var capture: Capture? = null
    private var stream: Stream? = null
    private var frame: Frame? = null
    private var orientation: Int? = null
    private var sequence = 0L
    private var waiting = false

    fun start(realtime: Boolean): Capture = synchronized(monitor) {
        endStream(409)
        orientation = null
        sequence = 0
        stream = Stream()
        Capture(realtime).also { capture = it }
    }

    fun stop(owner: Capture, changed: Boolean) = synchronized(monitor) {
        if (capture === owner) {
            endStream(if (changed) 409 else 503)
            capture = null
        }
    }

    fun suspendForGeometry(owner: Capture) = synchronized(monitor) {
        if (capture === owner) endStream(409)
    }

    fun resumeGeometry(owner: Capture) = synchronized(monitor) {
        if (capture === owner && stream == null) {
            orientation = null
            sequence = 0
            stream = Stream()
        }
    }

    private fun endStream(code: Int) {
        stream?.ended = code
        stream = null
        frame = null
        monitor.notifyAll()
    }

    fun received(owner: Capture, rotation: Int, timestamp: Long, receivedAt: Long): Stamp? = synchronized(monitor) {
        if (capture !== owner || stream == null) return null
        if (orientation != null && orientation != rotation) {
            endStream(409)
            stream = Stream()
            sequence = 0
        }
        orientation = rotation
        val current = checkNotNull(stream)
        if (timestamp <= 0 && !current.missingTimestamp) {
            current.missingTimestamp = true
            monitor.notifyAll()
        }
        Stamp(current.id, ++sequence, timestamp, receivedAt)
    }

    fun publish(stamp: Stamp, jpeg: ByteArray): Boolean = synchronized(monitor) {
        if (stream?.id != stamp.streamId || (frame?.stamp?.frameId ?: 0) >= stamp.frameId) return false
        frame = Frame(stamp, jpeg)
        monitor.notifyAll()
        true
    }

    fun diagnostics(selectedRealtime: Boolean): Diagnostics = synchronized(monitor) {
        val realtime = capture?.realtime ?: selectedRealtime
        Diagnostics(realtime, realtime && stream?.missingTimestamp != true, stream?.id, frame?.stamp?.frameId)
    }

    fun snapshot(fresh: Boolean, acceptedAt: Long): Result = synchronized(monitor) {
        val current = stream ?: return Result(503)
        if (!fresh) {
            val latest = frame?.takeIf { now() - it.stamp.receivedAt <= TimeUnit.MILLISECONDS.toNanos(CAMERA_FRAME_MAX_AGE_MS) }
            return if (latest == null) Result(503) else Result(200, latest)
        }
        if (waiting) return Result(503)
        if (capture?.realtime != true || current.missingTimestamp) return Result(501)
        waiting = true
        try {
            waitForFrame(current, acceptedAt)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Result(503)
        } finally {
            waiting = false
        }
    }

    private fun waitForFrame(current: Stream, acceptedAt: Long): Result {
        while (true) {
            current.ended?.let { return Result(it) }
            val remaining = TimeUnit.SECONDS.toNanos(2) - (now() - acceptedAt)
            if (remaining <= 0) return Result(504)
            if (current.missingTimestamp) return Result(501)
            val latest = frame
            if (latest != null && latest.stamp.streamId == current.id && latest.stamp.capturedAt > acceptedAt) {
                return Result(200, latest)
            }
            await(monitor, remaining)
        }
    }
}
