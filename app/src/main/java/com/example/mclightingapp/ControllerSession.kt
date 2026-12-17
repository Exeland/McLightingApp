package com.example.mclightingapp

import com.google.gson.JsonParser
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class SessionFailure(val explanation: String) {
    NETWORK("Controller unavailable on the selected network."),
    IDENTITY("The controller identity does not match the saved device."),
    TIMEOUT("The controller did not respond before the deadline."),
    REDIRECT("The controller redirected the request. Recheck its address."),
    PASSWORD("The controller rejected the password."),
    BUSY("The controller is busy or another client owns the session."),
    PROTOCOL("The controller did not confirm the requested session change."),
    ROUTE("Could not use the selected local network. Check Wi-Fi or VPN.")
}

internal class SessionException(val failure: SessionFailure) : IOException(failure.explanation)

internal fun validControllerPassword(password: String): Boolean =
    password.toByteArray(Charsets.UTF_8).size in 1..31 &&
        password.none { it.code < 0x20 || it.code == 0x7f }

internal class ControllerSession(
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

    private suspend fun verifyIdentity() {
        val reply = request("discovery.json")
        if (reply.code != 200 || parseDiscovery(reply.body, origin.host())?.deviceId != deviceId)
            throw SessionException(SessionFailure.IDENTITY)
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
