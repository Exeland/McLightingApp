package com.example.mclightingapp

import android.hardware.camera2.CameraCharacteristics
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.webkit.JavaScriptReplyProxy
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

internal class WebCameraDocument(
    private val activity: AppCompatActivity,
    private val origin: String,
    val token: String,
    private val rotation: () -> Int?,
    private val eligible: () -> Boolean,
    private val requestPermission: ((Boolean) -> Unit) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private var cameras: List<NativeCameraInfo> = emptyList()
    private var camera: NativeCameraInfo? = null
    private var resolution: Size? = null
    private var reply: JavaScriptReplyProxy? = null
    private var labels = activity.resources
    private var listing = false
    private var starting = false
    private var generation = 0
    private var timeout: Runnable? = null
    private var closed = false
    private var zoomRequest: String? = null
    private var zoomTimeout: Runnable? = null
    private var lastZoomAt: Long? = null
    private var capture: NativeCamera? = null
    private val snapshots = CameraSnapshots(SystemClock::elapsedRealtimeNanos)

    fun diagnostics() = camera?.let { snapshots.diagnostics(it.realtime) }

    fun receive(command: CameraCommand, target: JavaScriptReplyProxy) {
        if (closed || !eligible()) return
        reply = target
        when (command.action) {
            CameraAction.LIST -> {
                labels = command.language?.let {
                    val configuration = Configuration(activity.resources.configuration).apply {
                        setLocale(Locale.forLanguageTag(it))
                    }
                    activity.createConfigurationContext(configuration).resources
                } ?: activity.resources
                list()
            }
            CameraAction.START -> start()
            CameraAction.STOP -> stop()
            CameraAction.CONFIGURE -> configure(command)
            CameraAction.GET_ZOOM -> publishZoom(checkNotNull(command.key), "ok")
            CameraAction.SET_ZOOM -> setZoom(checkNotNull(command.key), command.value?.toFloatOrNull())
        }
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse {
        val acceptedAt = SystemClock.elapsedRealtimeNanos()
        val url = HttpUrl.parse(request.url.toString()) ?: return cameraResponse(403)
        val requestOrigin = request.requestHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value
        val mode = cameraSnapshotMode(url, request.method, request.isForMainFrame, requestOrigin, origin, token)
            ?: return cameraResponse(403)
        val result = snapshots.snapshot(mode == CameraSnapshotMode.FRESH, acceptedAt)
        return cameraResponse(result.code, origin, result.frame)
    }

    private fun list() {
        if (provider != null) {
            publish("source")
            return
        }
        if (listing) return
        listing = true
        try {
            val future = ProcessCameraProvider.getInstance(activity)
            future.addListener({
                listing = false
                if (closed || !eligible()) return@addListener
                try {
                    val available = future.get()
                    cameras = nativeCameras(available)
                    provider = available
                    camera = cameras.firstOrNull()
                    resolution = camera?.resolutions?.firstOrNull()
                } catch (_: Exception) {
                    publish("source", unavailable = true)
                    return@addListener
                }
                publish("source")
            }, ContextCompat.getMainExecutor(activity))
        } catch (_: RuntimeException) {
            listing = false
            publish("source", unavailable = true)
        }
    }

    private fun start() {
        if (starting || capture != null) return
        val available = provider ?: return
        val selected = camera ?: return
        val size = resolution ?: return
        starting = true
        val attempt = ++generation
        requestPermission { granted ->
            if (attempt != generation || closed || !eligible()) return@requestPermission
            if (!granted) {
                fail(attempt)
                return@requestPermission
            }
            try {
                val cameraCapture = NativeCamera(available, activity, selected, size, rotation, snapshots,
                    onReady = {
                        main.post {
                            if (generation == attempt && eligible() && starting) {
                                starting = false
                                cancelTimeout()
                                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                publish("started")
                            }
                        }
                    },
                    onFailure = { main.post { fail(attempt) } })
                capture = cameraCapture
                timeout = Runnable { fail(attempt) }.also { main.postDelayed(it, 5_000) }
                cameraCapture.start()
            } catch (_: RuntimeException) {
                fail(attempt)
            }
        }
    }

    private fun configure(command: CameraCommand) {
        when (command.key) {
            "cameraId" -> cameras.firstOrNull { it.id == command.value }?.let {
                stop(changed = camera?.id != it.id)
                camera = it
                resolution = it.resolutions.firstOrNull()
            }
            "resolutionId" -> camera?.resolutions?.firstOrNull { cameraResolutionId(it) == command.value }?.let {
                stop(changed = resolution != it)
                resolution = it
            }
        }
        publish("source")
    }

    private fun zoomState(): JSONObject {
        val active = capture?.zoom()
        val initial = camera?.initialZoom
        val zoom = active ?: initial?.let { NativeCamera.Zoom(it.minZoomRatio, it.maxZoomRatio, it.zoomRatio) }
        return JSONObject().put("supported", zoom?.supported == true)
            .put("available", active != null && !starting)
            .apply {
                if (zoom != null) {
                    put("min", zoom.min.toDouble())
                    put("max", zoom.max.toDouble())
                    put("current", zoom.current.toDouble())
                }
            }
    }

    private fun setZoom(id: String, ratio: Float?) {
        val current = capture
        val zoom = current?.zoom()
        val now = SystemClock.elapsedRealtime()
        val status = when {
            ratio == null || !ratio.isFinite() || ratio <= 0f -> "invalid"
            current == null || starting || zoom == null -> "inactive"
            !zoom.supported -> "unsupported"
            ratio !in zoom.min..zoom.max -> "out_of_range"
            zoomRequest != null || lastZoomAt?.let { now - it < 125 } == true -> "busy"
            ratio == zoom.current -> "ok"
            else -> null
        }
        if (status != null) {
            publishZoom(id, status)
            return
        }
        lastZoomAt = now
        zoomRequest = id
        val attempt = generation
        fun failed() {
            if (generation != attempt || zoomRequest != id) return
            clearZoomRequest()
            stop()
            if (eligible()) {
                publishZoom(id, "failed")
                publish("stopped", unavailable = true)
            }
        }
        zoomTimeout = Runnable(::failed).also { main.postDelayed(it, 5_000) }
        try {
            checkNotNull(current).setZoom(checkNotNull(ratio), applied = {
                if (generation == attempt && zoomRequest == id) {
                    clearZoomRequest()
                    if (eligible()) publishZoom(id, "ok")
                }
            }, failed = ::failed)
        } catch (_: RuntimeException) {
            failed()
        }
    }

    private fun clearZoomRequest() {
        zoomRequest = null
        zoomTimeout?.let(main::removeCallbacks)
        zoomTimeout = null
    }

    private fun publishZoom(id: String, status: String) {
        post(JSONObject().put("event", "zoom").put("id", id).put("status", status)
            .put("zoom", zoomState()).put("streamId", snapshots.diagnostics(false).streamId ?: JSONObject.NULL))
    }

    private fun cancelTimeout() {
        timeout?.let(main::removeCallbacks)
        timeout = null
    }

    private fun fail(attempt: Int) {
        if (generation != attempt || closed) return
        stop()
        if (eligible()) publish("stopped", unavailable = true)
    }

    fun stop(notify: Boolean = false, changed: Boolean = false) {
        val wasActive = starting || capture != null
        val interruptedZoom = zoomRequest
        clearZoomRequest()
        lastZoomAt = null
        generation++
        starting = false
        cancelTimeout()
        val previous = capture
        capture = null
        if (wasActive) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previous?.close(changed)
        if (!closed && eligible()) interruptedZoom?.let { publishZoom(it, "inactive") }
        if (wasActive && notify) publish("stopped")
    }

    fun close() {
        closed = true
        stop()
        reply = null
    }

    private fun publish(event: String, unavailable: Boolean = false) {
        val selected = camera
        val source = JSONObject()
            .put("state", if (selected == null || unavailable) "unavailable" else "ready")
            .put("captureState", if (capture != null && !starting) "streaming" else "idle")
        if (selected != null && !unavailable) {
            source.put("url", cameraSnapshotUrl(token))
                .put("zoom", zoomState())
                .put("cameraId", selected.id)
                .put("resolutionId", resolution?.let(::cameraResolutionId))
                .put("cameras", JSONArray().apply {
                    cameras.forEachIndexed { index, option ->
                        val label = when (option.facing) {
                            CameraCharacteristics.LENS_FACING_BACK -> R.string.camera_back
                            CameraCharacteristics.LENS_FACING_FRONT -> R.string.camera_front
                            else -> R.string.camera_external
                        }
                        put(JSONObject().put("id", option.id).put("label", labels.getString(label, index + 1)))
                    }
                })
                .put("resolutions", JSONArray().apply {
                    selected.resolutions.forEach {
                        put(JSONObject().put("id", cameraResolutionId(it)).put("label", "${it.width} × ${it.height}"))
                    }
                })
        }
        post(JSONObject().put("event", event).put("source", source))
    }

    private fun post(message: JSONObject) {
        try {
            reply?.postMessage(message.toString())
        } catch (_: IllegalStateException) {
            // Navigation can invalidate the reply channel before Android reports the new page.
        }
    }
}

internal fun cameraResponse(code: Int, origin: String? = null, frame: CameraSnapshots.Frame? = null): WebResourceResponse {
    val reason = when (code) {
        200 -> "OK"
        409 -> "Conflict"
        501 -> "Not Implemented"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Forbidden"
    }
    val jpeg = frame?.jpeg
    return WebResourceResponse(
        if (jpeg == null) "text/plain" else "image/jpeg",
        if (jpeg == null) "UTF-8" else null,
        code, reason, cameraSnapshotHeaders(origin, frame), ByteArrayInputStream(jpeg ?: ByteArray(0))
    )
}
