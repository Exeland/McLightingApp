package com.example.mclightingapp

import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class CameraContractTest {
    private val token = "current-document"
    private val origin = "http://192.168.4.1"

    @Test fun cameraCommandsAreLimitedToTheCurrentDocumentAndKnownParameters() {
        assertEquals(CameraCommand(CameraAction.LIST), CameraCommand.parse("$token|list", token))
        assertEquals(CameraCommand(CameraAction.LIST, language = "ru"), CameraCommand.parse("$token|list|ru", token))
        assertEquals(CameraCommand(CameraAction.LIST, language = "en"), CameraCommand.parse("$token|list|en", token))
        assertNull(CameraCommand.parse("$token|list|de", token))
        assertEquals(CameraCommand(CameraAction.START), CameraCommand.parse("$token|start", token))
        assertEquals(CameraCommand(CameraAction.STOP), CameraCommand.parse("$token|stop", token))
        assertEquals(CameraCommand(CameraAction.CONFIGURE, "resolutionId", "640x480"),
            CameraCommand.parse("$token|configure|resolutionId|640x480", token))
        assertNull(CameraCommand.parse("old-document|start", token))
        assertNull(CameraCommand.parse("$token|start|extra", token))
        assertNull(CameraCommand.parse("$token|configure|audio|true", token))
        assertNull(CameraCommand.parse("$token|configure|cameraId|", token))
    }

    @Test fun zoomCommandsRequireCurrentTokenAndBoundedNumericRequestId() {
        assertEquals(CameraCommand(CameraAction.GET_ZOOM, key = "1"),
            CameraCommand.parse("$token|getZoom|1", token))
        assertEquals(CameraCommand(CameraAction.SET_ZOOM, key = "2", value = "1.5"),
            CameraCommand.parse("$token|setZoom|2|1.5", token))
        assertNull(CameraCommand.parse("old|setZoom|2|1.5", token))
        assertNull(CameraCommand.parse("$token|setZoom|abc|1.5", token))
        assertNull(CameraCommand.parse("$token|getZoom|12345678901234567", token))
        assertNull(CameraCommand.parse("$token|setZoom|2", token))
    }

    @Test fun snapshotsRequireCorsGetAndAnExactUrlForTheCurrentDocument() {
        val url = cameraSnapshotUrl(token)
        fun mode(address: String = url, method: String = "GET", frame: Boolean = false, source: String? = origin) =
            cameraSnapshotMode(requireNotNull(HttpUrl.parse(address)), method, frame, source, origin, token)

        assertEquals(CameraSnapshotMode.LATEST, mode())
        assertEquals(CameraSnapshotMode.FRESH, mode(address = "$url?fresh=1"))
        assertNull(mode(source = null))
        assertNull(mode(source = "https://192.168.4.1"))
        assertNull(mode(source = "$origin:8765"))
        assertNull(mode(method = "POST"))
        assertNull(mode(frame = true))
        assertNull(mode(address = cameraSnapshotUrl("old-document")))
        assertNull(mode(address = "$url?cache=off"))
        assertNull(mode(address = "$url?fresh=%31"))
        assertNull(mode(address = "$url?fresh=1&fresh=1"))
        assertNull(mode(address = "$url?fresh=1", source = null))
        assertNull(mode(address = url.replace("https:", "http:")))
    }
}
