package com.example.mclightingapp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

const val FIRMWARE_IMAGE = "firmware/McLighting.bin"
const val FIRMWARE_MANIFEST = "firmware/manifest.json"
private const val MAX_IMAGE = 0xF0000
private const val HARDWARE_PROFILE = "mclighting-esp8266-ota-f0000"

data class EmbeddedFirmware(
    val hardware: String, val version: String, val build: String, val api: Int,
    val size: Int, val sha256: String
) {
    fun verifiedImage(open: (String) -> InputStream): ByteArray =
        open(FIRMWARE_IMAGE).use { input ->
            val bytes = input.readBounded(size)
            if (bytes.size != size || bytes.sha256() != sha256) throw IOException("Embedded image integrity")
            bytes
        }

    companion object {
        fun read(open: (String) -> InputStream): EmbeddedFirmware? {
            val stream = try {
                open(FIRMWARE_MANIFEST)
            } catch (_: FileNotFoundException) {
                try {
                    open(FIRMWARE_IMAGE).close()
                } catch (_: FileNotFoundException) {
                    return null
                }
                throw IOException("Missing embedded manifest")
            }
            val json = stream.use { JsonParser().parse(it.readBounded(4096).toString(Charsets.UTF_8)).asJsonObject }
            require(json.number("manifest_version") == 1 && json.string("type") == "McLighting" &&
                json.string("file") == "McLighting.bin")
            val hardware = requireNotNull(json.string("hardware_id"))
            val version = requireNotNull(json.string("version"))
            val build = requireNotNull(json.string("build_id"))
            val api = requireNotNull(json.number("api_version"))
            val size = requireNotNull(json.number("size"))
            val sha256 = requireNotNull(json.string("sha256"))
            require(hardware == HARDWARE_PROFILE && versionParts(version) != null && build.matches(hash) &&
                api == 1 && size in 288..MAX_IMAGE && sha256.matches(hash))
            return EmbeddedFirmware(hardware, version, build, api, size, sha256)
        }
    }
}

data class InstalledFirmware(
    val version: String?, val hardware: String?, val build: String?, val api: Int?,
    val revision: String?, val sdk: String? = null, val legacyDiscoveryMatches: Boolean = false
) {
    companion object {
        fun parse(json: JsonObject): InstalledFirmware? {
            if (json.string("firmware") != "McLightingIDF") return null
            return InstalledFirmware(
                json.string("version"), json.string("hardware_id") ?: "".takeIf { json.has("hardware_id") },
                json.string("build_id"), json.number("api_version"), json.string("git_revision"),
                json.string("sdk_version") ?: "".takeIf { json.has("sdk_version") }
            )
        }
    }
}

enum class FirmwareStatus {
    CURRENT, UPDATE, LEGACY_CONFIRM, NEWER, INCOMPATIBLE, UNKNOWN, HARDWARE_UNKNOWN,
    DIFFERENT_BUILD, API_UNSUPPORTED, SDK_UNSUPPORTED
}

fun EmbeddedFirmware.status(installed: InstalledFirmware?): FirmwareStatus {
    if (installed?.hardware != null && installed.hardware != hardware) return FirmwareStatus.INCOMPATIBLE
    val current = versionParts(installed?.version) ?: return FirmwareStatus.UNKNOWN
    val target = versionParts(version) ?: return FirmwareStatus.UNKNOWN
    val comparison = current.indices.asSequence().map { current[it].compareTo(target[it]) }.firstOrNull { it != 0 } ?: 0
    return when {
        comparison > 0 -> FirmwareStatus.NEWER
        comparison == 0 && installed?.build == build -> FirmwareStatus.CURRENT
        comparison == 0 -> FirmwareStatus.DIFFERENT_BUILD
        installed?.api != api -> FirmwareStatus.API_UNSUPPORTED
        installed.hardware == hardware -> FirmwareStatus.UPDATE
        installed.legacyDiscoveryMatches && installed.version == "0.2.0" &&
            hardware == HARDWARE_PROFILE && version == "0.2.1" && api == 1 ->
            if (installed.sdk == null || installed.sdk.matches(legacySdk)) FirmwareStatus.LEGACY_CONFIRM
            else FirmwareStatus.SDK_UNSUPPORTED
        else -> FirmwareStatus.HARDWARE_UNKNOWN
    }
}

fun EmbeddedFirmware.confirmed(installed: InstalledFirmware?): Boolean =
    installed != null && installed.version == version &&
        (installed.hardware == null || installed.hardware == hardware) &&
        (installed.build == null || installed.build == build)

private val legacySdk = Regex("v?3\\.4(?:[.\\-][A-Za-z0-9._-]+)?")
private val hash = Regex("[0-9a-f]{64}")
private val versionFormat = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
private fun versionParts(version: String?): List<Long>? {
    if (version == null || version.length > 31 || !versionFormat.matches(version)) return null
    return version.split('.').map { it.toLongOrNull() ?: return null }
}

fun JsonObject.string(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

fun JsonObject.number(key: String): Int? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()

private fun InputStream.readBounded(limit: Int): ByteArray {
    val result = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, limit - result.size() + 1))
        if (count < 0) return result.toByteArray()
        if (count + result.size() > limit) throw IOException("Firmware asset exceeds size limit")
        result.write(buffer, 0, count)
    }
}

private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
