package com.example.mclightingapp

import com.google.gson.JsonParser
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okio.BufferedSink
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

enum class SessionFailure(val explanation: String) {
    NETWORK("Controller unavailable on the selected network."),
    TIMEOUT("The controller did not respond before the deadline."),
    IDENTITY("The controller identity does not match the saved device."),
    REDIRECT("The controller redirected the request. Recheck its address."),
    PASSWORD("The controller rejected the password."),
    BUSY("The controller is busy or another client owns the session."),
    PROTOCOL("The controller did not confirm the requested session change."),
    ROUTE("Could not use the selected local network. Check Wi-Fi or VPN.")
}

class SessionException(val failure: SessionFailure) : IOException(failure.explanation)

fun validControllerPassword(password: String): Boolean =
    password.toByteArray(Charsets.UTF_8).size in 1..31 &&
        password.none { it.code < 0x20 || it.code == 0x7f }

class ControllerSession(
    private val origin: HttpUrl,
    private val deviceId: String,
    client: OkHttpClient,
    private val networkStillSelected: () -> Boolean = { true },
    private val log: (String) -> Unit = {}
) {
    var onHttpCode: (Int) -> Unit = {}
    var reportsWebStatus: Boolean = false
        private set
    private val http = client.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .build()

    suspend fun hasSession(): Boolean {
        verifyIdentity()
        val active = sessionActive()
        if (active) verifyIdentity()
        return active
    }

    suspend fun firmwareInfo(): InstalledFirmware? {
        val before = verifiedFirmwareDiscovery()
        val reply = request("info.json")
        if (reply.code in listOf(401, 403, 404)) throw SessionException(SessionFailure.PASSWORD)
        if (reply.code != 200) throw SessionException(SessionFailure.PROTOCOL)
        val info = InstalledFirmware.parse(JsonParser().parse(reply.body).asJsonObject)
            ?: throw SessionException(SessionFailure.PROTOCOL)
        val after = verifiedFirmwareDiscovery()
        if (before != after || info.version != after.version ||
            (after.hardware != null && after.hardware != info.hardware))
            throw SessionException(SessionFailure.IDENTITY)
        return info.copy(legacyDiscoveryMatches = after.hardware == null && after.api == 1)
    }

    private suspend fun verifiedFirmwareDiscovery(): InstalledFirmware =
        discoveryFirmware() ?: throw SessionException(SessionFailure.IDENTITY)

    suspend fun discoveryFirmware(): InstalledFirmware? {
        val reply = request("discovery.json")
        if (reply.code != 200 || parseDiscovery(reply.body, origin.host())?.deviceId != deviceId) return null
        return InstalledFirmware.parse(JsonParser().parse(reply.body).asJsonObject)
    }

    enum class OtaReply { BLOCKED, REBOOTING, MANUAL_REBOOT, UNCONFIRMED }

    suspend fun uploadFirmware(
        firmware: EmbeddedFirmware, image: ByteArray, canSend: () -> Boolean,
        legacyConsent: InstalledFirmware? = null, progress: (Int) -> Unit
    ): OtaReply {
        val installed = firmwareProbe { firmwareInfo() }
        val eligible = when (firmware.status(installed)) {
            FirmwareStatus.UPDATE -> legacyConsent == null
            FirmwareStatus.LEGACY_CONFIRM -> installed == legacyConsent
            else -> false
        }
        if (!eligible || !canSend()) return OtaReply.BLOCKED
        if (!networkStillSelected()) throw SessionException(SessionFailure.ROUTE)
        val client = http.newBuilder().readTimeout(240, TimeUnit.SECONDS).build()
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = MediaType.parse("application/octet-stream")
            override fun contentLength() = image.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                for (offset in image.indices step 8192) {
                    if (!networkStillSelected()) throw SessionException(SessionFailure.ROUTE)
                    val count = minOf(8192, image.size - offset)
                    sink.write(image, offset, count).flush()
                    progress((offset + count) * 100 / image.size)
                }
            }
        }
        val url = origin.newBuilder().addPathSegment("run").addQueryParameter("cmd", "ota").build()
        val reply = exchange(client, Request.Builder().url(url).header("Connection", "close").post(body).build(), 240_000)
        return when (reply.body.trim().takeIf { reply.code == 200 }) {
            "File uploaded successfully - reboot in 5s!" -> OtaReply.REBOOTING
            "File uploaded successfully - manual reboot required!" -> OtaReply.MANUAL_REBOOT
            else -> OtaReply.UNCONFIRMED
        }
    }

    suspend fun login(password: String) {
        require(validControllerPassword(password))
        verifyIdentity()
        val reply = request("run", "pswd $password")
        if (reply.code == 404) throw SessionException(SessionFailure.PASSWORD)
        if (reply.code != 200 || reply.body.trim() != "OK" || !sessionActive())
            throw SessionException(SessionFailure.PROTOCOL)
    }

    suspend fun logout() {
        verifyIdentity()
        if (!sessionActive()) return
        val reply = request("run", "logout")
        if (reply.code != 200 || reply.body.trim() != "OK" || sessionActive())
            throw SessionException(SessionFailure.PROTOCOL)
    }

    internal suspend fun discoverDeviceId(): String? {
        val reply = request("discovery.json")
        return if (reply.code == 200) parseDiscovery(reply.body, origin.host())?.deviceId else null
    }

    private suspend fun verifyIdentity() {
        if (discoverDeviceId() != deviceId) throw SessionException(SessionFailure.IDENTITY)
    }

    private suspend fun sessionActive(): Boolean {
        reportsWebStatus = false
        val reply = request("info.json")
        if (reply.code == 404 || reply.code == 401 || reply.code == 403) return false
        if (reply.code == 200) {
            val firmware = try {
                JsonParser().parse(reply.body).asJsonObject.get("firmware")?.asString
            } catch (_: RuntimeException) {
                null
            }
            if (firmware == "McLightingIDF") {
                reportsWebStatus = reply.webStatusVersion == "1"
                return true
            }
        }
        throw SessionException(SessionFailure.PROTOCOL)
    }

    private data class Reply(val code: Int, val body: String, val webStatusVersion: String?)

    private suspend fun request(path: String, command: String? = null): Reply {
        if (!networkStillSelected()) throw SessionException(SessionFailure.ROUTE)
        val url = origin.newBuilder().addPathSegment(path).apply {
            if (command != null) addQueryParameter("cmd", command)
        }.build()
        val request = Request.Builder().url(url).header("Connection", "close").apply {
            if (command != null) post(RequestBody.create(null, ByteArray(0)))
        }.build()
        val reply = exchange(http, request, 3000)
        if (!networkStillSelected()) throw SessionException(SessionFailure.ROUTE)
        log("$path: HTTP ${reply.code}")
        onHttpCode(reply.code)
        if (reply.code in 300..399) throw SessionException(SessionFailure.REDIRECT)
        if (reply.code == 503) throw SessionException(SessionFailure.BUSY)
        return reply
    }

    private suspend fun exchange(client: OkHttpClient, request: Request, timeout: Long): Reply =
        withTimeoutOrNull<Reply>(timeout) {
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        val failure = transportFailure(e)
                        log("Controller transport failure ${e.javaClass.simpleName}")
                        continuation.resumeWith(Result.failure(SessionException(failure)))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                val source = it.body()?.source()
                                val body = if (it.code() == 200 && source != null &&
                                    !source.request(2049L)) source.readUtf8() else ""
                                Reply(it.code(), body, it.header("McLighting-Web-Status"))
                            }
                        } catch (e: IOException) {
                            continuation.resumeWith(Result.failure(SessionException(transportFailure(e))))
                            return
                        }
                        continuation.resume(result)
                    }
                })
            }
        } ?: throw SessionException(SessionFailure.TIMEOUT)

    private fun transportFailure(error: IOException): SessionFailure = when {
        !networkStillSelected() || "Binding socket to network" in error.message.orEmpty() -> SessionFailure.ROUTE
        error is SessionException -> error.failure
        error is java.net.SocketTimeoutException -> SessionFailure.TIMEOUT
        else -> SessionFailure.NETWORK
    }
}
