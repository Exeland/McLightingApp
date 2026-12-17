package com.example.mclightingapp

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class CameraSnapshotsTest {
    private val deadline = TimeUnit.SECONDS.toNanos(2)

    @Test fun onlySensorTimeStrictlyAfterAcceptanceQualifies() {
        var clock = 100L
        val jpeg = byteArrayOf(42)
        lateinit var snapshots: CameraSnapshots
        lateinit var owner: CameraSnapshots.Capture
        var wake = 0
        snapshots = CameraSnapshots({ clock }) { _, _ ->
            clock++
            val stamp = snapshots.received(owner, 0, if (++wake == 1) 100 else 101, clock)!!
            snapshots.publish(stamp, jpeg)
        }
        owner = snapshots.start(true)
        val old = snapshots.received(owner, 0, 99, 99)!!
        snapshots.publish(old, byteArrayOf(1))
        assertEquals(1L, snapshots.snapshot(false, 100).frame!!.stamp.frameId)
        val response = snapshots.snapshot(true, 100)
        assertEquals(200, response.code)
        assertEquals(2, wake)
        val frame = response.frame!!
        assertSame(jpeg, frame.jpeg)
        assertEquals(3L, frame.stamp.frameId)
        val headers = cameraSnapshotHeaders("http://controller", frame)
        assertEquals("3", headers["X-Camera-Frame-Id"])
        assertEquals(old.streamId, headers["X-Camera-Stream-Id"])
        assertEquals("X-Camera-Stream-Id, X-Camera-Frame-Id", headers["Access-Control-Expose-Headers"])
        assertEquals("http://controller", headers["Access-Control-Allow-Origin"])
        assertEquals("no-store", headers["Cache-Control"])
    }

    @Test fun lateEncodingAndExactDeadlineNeverReturnCachedJpeg() {
        var clock = 100L
        lateinit var snapshots: CameraSnapshots
        lateinit var owner: CameraSnapshots.Capture
        lateinit var old: CameraSnapshots.Stamp
        var wake = 0
        snapshots = CameraSnapshots({ clock }) { _, _ ->
            if (++wake == 1) {
                clock++
                snapshots.publish(old, byteArrayOf(1))
            } else {
                clock = 100 + deadline
                snapshots.publish(snapshots.received(owner, 0, 101, clock)!!, byteArrayOf(2))
            }
        }
        owner = snapshots.start(true)
        old = snapshots.received(owner, 0, 99, 99)!!
        assertEquals(CameraSnapshots.Result(504), snapshots.snapshot(true, 100))
        assertEquals(2, wake)
        assertEquals(200, snapshots.snapshot(false, clock).code)
        clock += TimeUnit.MILLISECONDS.toNanos(CAMERA_FRAME_MAX_AGE_MS) + 1
        assertEquals(503, snapshots.snapshot(false, clock).code)
    }

    @Test fun unsupportedTimestampDoesNotDisableOrdinarySnapshot() {
        val snapshots = CameraSnapshots({ 100L })
        val unknown = snapshots.start(false)
        snapshots.publish(snapshots.received(unknown, 0, 80, 90)!!, byteArrayOf(1))
        assertEquals(501, snapshots.snapshot(true, 100).code)
        assertEquals(200, snapshots.snapshot(false, 100).code)
        val realtime = snapshots.start(true)
        snapshots.publish(snapshots.received(realtime, 0, 0, 90)!!, byteArrayOf(2))
        assertEquals(501, snapshots.snapshot(true, 100).code)
        assertEquals(200, snapshots.snapshot(false, 100).code)
        assertFalse(snapshots.diagnostics(true).supportsFresh)
    }

    @Test fun orientationAndConfigurationInvalidateTheOldStreamAndWakeWaiters() {
        lateinit var snapshots: CameraSnapshots
        lateinit var owner: CameraSnapshots.Capture
        var rotation = true
        snapshots = CameraSnapshots({ 100L }) { _, _ ->
            if (rotation) snapshots.received(owner, 90, 101, 101)
            else snapshots.stop(owner, changed = true)
        }
        owner = snapshots.start(true)
        val old = snapshots.received(owner, 0, 90, 90)!!
        assertEquals(409, snapshots.snapshot(true, 100).code)
        assertNotEquals(old.streamId, snapshots.diagnostics(true).streamId)
        assertFalse(snapshots.publish(old, byteArrayOf(1)))
        rotation = false
        assertEquals(409, snapshots.snapshot(true, 100).code)
        assertEquals(503, snapshots.snapshot(false, 100).code)
    }

    @Test fun zoomInvalidatesCacheAndRejectsLatePublicationsFromTheOldStream() {
        lateinit var snapshots: CameraSnapshots
        lateinit var owner: CameraSnapshots.Capture
        var enterTransition = true
        snapshots = CameraSnapshots({ 100L }) { _, _ ->
            if (enterTransition) {
                enterTransition = false
                snapshots.suspendForGeometry(owner)
            } else {
                snapshots.publish(snapshots.received(owner, 0, 101, 102)!!, byteArrayOf(2))
            }
        }
        owner = snapshots.start(true)
        val old = snapshots.received(owner, 0, 99, 99)!!
        assertTrue(snapshots.publish(old, byteArrayOf(1)))
        assertEquals(409, snapshots.snapshot(true, 100).code)
        assertEquals(503, snapshots.snapshot(false, 100).code)
        assertNull(snapshots.received(owner, 0, 100, 100))
        snapshots.resumeGeometry(owner)
        assertFalse(snapshots.publish(old, byteArrayOf(1)))
        val result = snapshots.snapshot(true, 100)
        assertEquals(200, result.code)
        assertNotEquals(old.streamId, result.frame!!.stamp.streamId)
        assertEquals(1L, result.frame.stamp.frameId)
        assertArrayEquals(byteArrayOf(2), result.frame.jpeg)
    }

    @Test fun singleWaiterIsReleasedOnStopAndInterruption() {
        val entered = CountDownLatch(1)
        val clock = AtomicLong(100)
        val snapshots = CameraSnapshots(clock::get) { monitor, nanos ->
            entered.countDown()
            TimeUnit.NANOSECONDS.timedWait(monitor, nanos)
        }
        val owner = snapshots.start(true)
        val result = FutureTask { snapshots.snapshot(true, 100) }
        val worker = Thread(result).apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(503, snapshots.snapshot(true, 100).code)
            worker.interrupt()
            assertEquals(503, result.get(2, TimeUnit.SECONDS).code)
            snapshots.publish(snapshots.received(owner, 0, 101, 101)!!, byteArrayOf(1))
            assertEquals(200, snapshots.snapshot(true, 100).code)
        } finally {
            snapshots.stop(owner, changed = false)
        }
    }

    @Test fun stopAndUnexpectedExceptionAlsoReleaseTheSlot() {
        lateinit var snapshots: CameraSnapshots
        lateinit var owner: CameraSnapshots.Capture
        var fail = true
        snapshots = CameraSnapshots({ 100L }) { _, _ ->
            if (fail) error("test failure")
            snapshots.stop(owner, changed = false)
        }
        owner = snapshots.start(true)
        assertThrows(IllegalStateException::class.java) { snapshots.snapshot(true, 100) }
        fail = false
        assertEquals(503, snapshots.snapshot(true, 100).code)
        assertNull(snapshots.diagnostics(true).streamId)
        owner = snapshots.start(true)
        snapshots.publish(snapshots.received(owner, 0, 101, 101)!!, byteArrayOf(1))
        assertEquals(200, snapshots.snapshot(true, 100).code)
    }
}
