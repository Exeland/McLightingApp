/*
 * @FilePath: app/src/test/java/com/example/mclightingapp/EmbeddedFirmwareTest.kt
 * @Description: All rights to copy, modify, distribute, and reproduce this software are reserved by Exeland (K. V. Nikitin).
 * @Author: Exeland (K. V. Nikitin)
 * @Date: 2026-12-18
 * @Copyright: Copyright (c) 2026 Exeland (K. V. Nikitin). All rights reserved.
 * @Contact: exeland86@gmail.com
 */

package com.example.mclightingapp

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest

class EmbeddedFirmwareTest {
    private val image = ByteArray(300) { it.toByte() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(image)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private val build = "a".repeat(64)
    private val hardware = "mclighting-esp8266-ota-f0000"
    private val manifest = """
        {"manifest_version":1,"type":"McLighting","hardware_id":"$hardware",
         "version":"0.10.0","build_id":"$build","api_version":1,"file":"McLighting.bin",
         "size":300,"sha256":"$hash"}
    """.trimIndent()
    private val bundle = requireNotNull(EmbeddedFirmware.read { path ->
        if (path != FIRMWARE_MANIFEST) throw java.io.FileNotFoundException(path)
        manifest.byteInputStream()
    })

    @Test fun otaReadsTheSharedEsp8266Image() {
        val usbManifest = """
            {"format_version":1,"product":"McLightingIDF","chip":"esp8266","flash_size_bytes":4194304,
             "firmware_version":"1.0.0","images":[{"role":"application","file":"McLighting.bin",
             "size":300,"sha256":"$hash"}]}
        """.trimIndent()
        fun open(path: String) = when (path) {
            "$FIRMWARE_BUNDLE/manifest.json" -> usbManifest.byteInputStream()
            "$FIRMWARE_BUNDLE/McLighting.bin" -> image.inputStream()
            else -> throw java.io.FileNotFoundException(path)
        }
        val embedded = requireNotNull(EmbeddedFirmware.read(::open))
        assertArrayEquals(image, embedded.verifiedImage(::open))
    }

    @Test fun otaStillReadsLegacyAssets() {
        fun open(path: String) = when (path) {
            FIRMWARE_MANIFEST -> manifest.byteInputStream()
            FIRMWARE_IMAGE -> image.inputStream()
            else -> throw java.io.FileNotFoundException(path)
        }
        val embedded = requireNotNull(EmbeddedFirmware.read(::open))
        assertArrayEquals(image, embedded.verifiedImage(::open))
    }

    @Test fun digestRejectsAlteredOrTruncatedAssets() {
        assertArrayEquals(image, bundle.verifiedImage { image.inputStream() })
        assertThrows(IOException::class.java) {
            bundle.verifiedImage { image.clone().apply { this[42] = 0 }.inputStream() }
        }
        assertThrows(IOException::class.java) { bundle.verifiedImage { image.copyOf(299).inputStream() } }
    }

    @Test fun numericVersionsDoNotImplyBuildIdentityOrAllowDowngrades() {
        fun state(version: String?, hardwareId: String? = hardware, id: String? = null) =
            bundle.status(InstalledFirmware(version, hardwareId, id, 1, null))
        assertEquals(FirmwareStatus.UPDATE, state("0.9.99"))
        assertEquals(FirmwareStatus.NEWER, state("0.11.0"))
        assertEquals(FirmwareStatus.DIFFERENT_BUILD, state("0.10.0", id = "b".repeat(64)))
        assertEquals(FirmwareStatus.CURRENT, state("0.10.0", id = build))
        assertEquals(FirmwareStatus.HARDWARE_UNKNOWN, state("0.9.0", null))
        assertEquals(FirmwareStatus.UNKNOWN, state(null))
        assertEquals(FirmwareStatus.INCOMPATIBLE, state("0.9.0", "other-hardware"))
    }
}
