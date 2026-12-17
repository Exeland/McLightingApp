package com.example.mclightingapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ZoomState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal data class NativeCameraInfo(val id: String, val facing: Int?, val resolutions: List<Size>, val realtime: Boolean, val initialZoom: ZoomState?)

internal fun cameraResolutionId(size: Size) = "${size.width}x${size.height}"

private fun Size.withinFrameLimit() = width.toLong() * height <= 1920L * 1080

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal fun nativeCameras(provider: ProcessCameraProvider): List<NativeCameraInfo> =
    provider.availableCameraInfos.mapNotNull { info ->
        val metadata = Camera2CameraInfo.from(info)
        val sizes = metadata.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter { it.withinFrameLimit() }
            .distinct().sortedBy { abs(maxOf(it.width, it.height) - 640) + abs(minOf(it.width, it.height) - 480) }
        val facing = metadata.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
        val realtime = metadata.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        if (sizes.isEmpty()) null else NativeCameraInfo(metadata.cameraId, facing, sizes, realtime, info.zoomState.value)
    }.sortedBy { it.facing != CameraCharacteristics.LENS_FACING_BACK }

/** One analysis use case bound to the activity, with no viewfinder or image storage. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class NativeCamera(
    private val provider: ProcessCameraProvider,
    private val owner: AppCompatActivity,
    private val camera: NativeCameraInfo,
    resolution: Size,
    private val rotation: () -> Int?,
    private val snapshots: CameraSnapshots,
    private val onReady: () -> Unit,
    private val onFailure: () -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val active = AtomicBoolean(true)
    private var capture: CameraSnapshots.Capture? = null
    private var ready = false
    private var boundCamera: Camera? = null
    private var confirmedRatio: Float? = null
    private val geometryLock = Object()
    private var geometry: ZoomGeometry? = null

    private class ZoomGeometry(val ratio: Float, val crop: Rect?, var applied: (() -> Unit)?) {
        val timestamps = LinkedHashSet<Long>()
        var cameraConfirmed = false
    }

    private val metadataCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            synchronized(geometryLock) {
                val expected = geometry ?: return
                val matches = if (expected.crop != null) {
                    request.get(CaptureRequest.SCALER_CROP_REGION) == expected.crop &&
                        result.get(CaptureResult.SCALER_CROP_REGION)?.let { actual ->
                            // Camera2 can align the crop to hardware pixel boundaries.
                            abs(actual.left - expected.crop.left) <= 2 && abs(actual.top - expected.crop.top) <= 2 &&
                                abs(actual.right - expected.crop.right) <= 2 && abs(actual.bottom - expected.crop.bottom) <= 2
                        } == true
                } else {
                    Build.VERSION.SDK_INT >= 30 && request.get(CaptureRequest.CONTROL_ZOOM_RATIO) == expected.ratio &&
                        result.get(CaptureResult.CONTROL_ZOOM_RATIO)?.let { abs(it - expected.ratio) <= 0.0001f } == true
                }
                if (!matches) return
                expected.timestamps.add(timestamp)
                if (expected.timestamps.size > 16) expected.timestamps.remove(expected.timestamps.first())
                geometryLock.notifyAll()
            }
        }
    }
    private var lastAnalysisAt: Long? = null
    private val displays = owner.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (active.get()) rotation()?.let { analysis.targetRotation = it }
        }
    }
    private val selector = CameraSelector.Builder().addCameraFilter { infos ->
        infos.filter { Camera2CameraInfo.from(it).cameraId == camera.id }
    }.build()
    private val analysis = ImageAnalysis.Builder().also {
        Camera2Interop.Extender(it).setSessionCaptureCallback(metadataCallback)
    }
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .setTargetRotation(rotation() ?: Surface.ROTATION_0)
        .setResolutionSelector(ResolutionSelector.Builder().setResolutionFilter { sizes, _ ->
            sizes.filter { it.withinFrameLimit() }
                .sortedBy { abs(it.width - resolution.width) + abs(it.height - resolution.height) }
        }.build())
        .build()

    fun start() {
        capture = snapshots.start(camera.realtime)
        analysis.setAnalyzer(executor, ::analyze)
        boundCamera = provider.bindToLifecycle(owner, selector, analysis).also {
            confirmedRatio = it.cameraInfo.zoomState.value?.zoomRatio
        }
        displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    data class Zoom(val min: Float, val max: Float, val current: Float) {
        val supported get() = min < max
    }

    fun zoom(): Zoom? {
        val state = boundCamera?.cameraInfo?.zoomState?.value ?: return null
        return Zoom(state.minZoomRatio, state.maxZoomRatio, confirmedRatio ?: state.zoomRatio)
    }

    fun setZoom(ratio: Float, applied: () -> Unit, failed: () -> Unit) {
        val selected = checkNotNull(boundCamera)
        val ownerCapture = checkNotNull(capture)
        val metadata = Camera2CameraInfo.from(selected.cameraInfo)
        val usesRatio = Build.VERSION.SDK_INT >= 30 &&
            metadata.getCameraCharacteristic(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
        val crop = if (usesRatio) null else {
            val sensor = checkNotNull(metadata.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
            // Match the request generated by CameraX 1.4.2 for older Camera2 devices.
            val width = sensor.width() / ratio
            val height = sensor.height() / ratio
            val left = (sensor.width() - width) / 2
            val top = (sensor.height() - height) / 2
            Rect(left.toInt(), top.toInt(), (left + width).toInt(), (top + height).toInt())
        }
        val expected = ZoomGeometry(ratio, crop) {
            confirmedRatio = selected.cameraInfo.zoomState.value?.zoomRatio ?: ratio
            applied()
        }
        synchronized(geometryLock) {
            snapshots.suspendForGeometry(ownerCapture)
            geometry = expected
            geometryLock.notifyAll()
        }
        val future = selected.cameraControl.setZoomRatio(ratio)
        future.addListener({
            if (!active.get()) return@addListener
            try {
                future.get()
                synchronized(geometryLock) {
                    expected.cameraConfirmed = true
                    geometryLock.notifyAll()
                }
            } catch (_: Exception) {
                failed()
            }
        }, ContextCompat.getMainExecutor(owner))
    }

    private fun stamp(image: ImageProxy): CameraSnapshots.Stamp? = synchronized(geometryLock) {
        val ownerCapture = capture ?: return null
        val info = image.imageInfo
        val receivedAt = SystemClock.elapsedRealtimeNanos()
        val expected = geometry
        if (expected != null) {
            val deadline = SystemClock.elapsedRealtime() + 100
            while (active.get() && geometry === expected &&
                (!expected.cameraConfirmed || info.timestamp !in expected.timestamps)) {
                if (!expected.cameraConfirmed) return null
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return null
                geometryLock.wait(remaining)
            }
            if (!active.get() || geometry !== expected) return null
            snapshots.resumeGeometry(ownerCapture)
        }
        snapshots.received(ownerCapture, info.rotationDegrees, info.timestamp, receivedAt)
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (!active.get()) return
            val stamp = stamp(image) ?: return
            val now = SystemClock.elapsedRealtime()
            if (lastAnalysisAt?.let { now - it < 100 } == true) return
            lastAnalysisAt = now
            val jpeg = encodeJpeg(image) ?: return
            synchronized(geometryLock) {
                if (snapshots.publish(stamp, jpeg)) {
                    geometry?.applied?.let {
                        geometry?.applied = null
                        ContextCompat.getMainExecutor(owner).execute {
                            if (active.get()) it()
                        }
                    }
                    if (!ready) {
                        ready = true
                        onReady()
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: RuntimeException) {
            onFailure()
        } finally {
            image.close()
        }
    }

    private fun encodeJpeg(image: ImageProxy): ByteArray? {
        val bitmap = image.toBitmap()
        try {
            val degrees = image.imageInfo.rotationDegrees
            val oriented = if (degrees == 0) bitmap else Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true
            )
            try {
                val output = ByteArrayOutputStream()
                if (!oriented.compress(Bitmap.CompressFormat.JPEG, 85, output) ||
                    output.size() > MAX_CAMERA_JPEG_BYTES) return null
                return output.toByteArray()
            } finally {
                if (oriented !== bitmap) oriented.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun close(changed: Boolean) {
        if (!active.getAndSet(false)) return
        synchronized(geometryLock) {
            capture?.let { snapshots.stop(it, changed) }
            geometryLock.notifyAll()
        }
        displays.unregisterDisplayListener(displayListener)
        analysis.clearAnalyzer()
        provider.unbind(analysis)
        executor.shutdown()
    }
}
