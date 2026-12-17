package com.example.mclightingapp

import okhttp3.HttpUrl

internal const val CAMERA_ASSET_HOST = "appassets.androidplatform.net"
internal const val MAX_CAMERA_JPEG_BYTES = 4 * 1024 * 1024
internal const val CAMERA_FRAME_MAX_AGE_MS = 2_000L

internal fun cameraSnapshotUrl(token: String) = "https://$CAMERA_ASSET_HOST/camera/snapshot/$token"

internal enum class CameraSnapshotMode { LATEST, FRESH }

internal fun cameraSnapshotMode(
    url: HttpUrl, method: String, mainFrame: Boolean, origin: String?, controllerOrigin: String, token: String
): CameraSnapshotMode? {
    if (mainFrame || method != "GET" || origin != controllerOrigin) return null
    val base = cameraSnapshotUrl(token)
    return when (url.toString()) {
        base -> CameraSnapshotMode.LATEST
        "$base?fresh=1" -> CameraSnapshotMode.FRESH
        else -> null
    }
}

internal fun cameraSnapshotHeaders(origin: String?, frame: CameraSnapshots.Frame?): Map<String, String> =
    buildMap {
        put("Cache-Control", "no-store")
        if (origin != null) put("Access-Control-Allow-Origin", origin)
        if (frame != null) {
            put("X-Camera-Stream-Id", frame.stamp.streamId)
            put("X-Camera-Frame-Id", frame.stamp.frameId.toString())
            put("Access-Control-Expose-Headers", "X-Camera-Stream-Id, X-Camera-Frame-Id")
        }
    }

internal enum class CameraAction { LIST, START, STOP, CONFIGURE, GET_ZOOM, SET_ZOOM }

internal data class CameraCommand(
    val action: CameraAction, val key: String? = null, val value: String? = null, val language: String? = null
) {
    companion object {
        private fun requestId(value: String) = value.length in 1..16 && value.all { it in '0'..'9' }

        fun parse(message: String, token: String): CameraCommand? {
            if (message.length > 200) return null
            val parts = message.split('|')
            if (parts.firstOrNull() != token) return null
            if (parts.size == 3 && parts[1] == "list" && parts[2] in listOf("ru", "en")) {
                return CameraCommand(CameraAction.LIST, language = parts[2])
            }
            if (parts.size == 2) return when (parts[1]) {
                "list" -> CameraCommand(CameraAction.LIST)
                "start" -> CameraCommand(CameraAction.START)
                "stop" -> CameraCommand(CameraAction.STOP)
                else -> null
            }
            if (parts.size == 3 && parts[1] == "getZoom" && requestId(parts[2])) {
                return CameraCommand(CameraAction.GET_ZOOM, key = parts[2])
            }
            if (parts.size == 4 && parts[1] == "setZoom" && requestId(parts[2])) {
                return CameraCommand(CameraAction.SET_ZOOM, key = parts[2], value = parts[3])
            }
            if (parts.size == 4 && parts[1] == "configure" &&
                parts[2] in listOf("cameraId", "resolutionId") && parts[3].isNotEmpty()
            ) return CameraCommand(CameraAction.CONFIGURE, parts[2], parts[3])
            return null
        }
    }
}

