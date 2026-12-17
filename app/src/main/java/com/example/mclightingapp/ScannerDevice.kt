package com.example.mclightingapp

import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class ProbeFailure(val label: String) {
    NO_RESPONSE("No controller responded"),
    NETWORK("Network connection failed"),
    TIMEOUT("HTTP request timed out"),
    AUTHORIZATION("HTTP authorization required"),
    INCOMPATIBLE("Incompatible HTTP response"),
    BINDING("Wi-Fi binding denied. Check VPN or device network policy.")
}

internal class ScannerDevice(
    client: OkHttpClient = OkHttpClient(),
    private val log: (String, Throwable?) -> Unit = { _, _ -> }
) {
    internal class ProbeException(val failure: ProbeFailure) : IOException()
    private val client = client.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(650, TimeUnit.MILLISECONDS)
        .readTimeout(1000, TimeUnit.MILLISECONDS)
        .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 8 })
        .build()

    suspend fun scan(
        addresses: List<String>,
        onFailure: (ProbeFailure) -> Unit = {},
        discoveryOnly: Boolean = false,
        onChecked: (DevListItem?) -> Unit
    ) = coroutineScope {
        val permits = Semaphore(8)
        addresses.distinct().forEach { address ->
            launch {
                permits.withPermit {
                    val device = try {
                        probe(address, discoveryOnly).also { if (it == null) onFailure(ProbeFailure.INCOMPATIBLE) }
                    } catch (e: ProbeException) {
                        if (e.failure == ProbeFailure.BINDING) throw e
                        onFailure(e.failure)
                        null
                    }
                    ensureActive()
                    onChecked(device)
                }
            }
        }
    }

    private suspend fun probe(address: String, discoveryOnly: Boolean): DevListItem? {
        val discovery = request(address, "/discovery.json", 2048)
        if (discovery.code == 200) return parseDiscovery(discovery.body, address)
        if (discoveryOnly || discovery.code != 404) return null
        val type = get(address, "/run?cmd=getdevtype")
        val name = when (type) {
            "McLighting" -> get(address, "/run?cmd=getname")?.takeIf {
                it.length in 1..96 && it.none { ch -> ch.isISOControl() || ch == '<' || ch == '>' }
            }
            "OK" -> if (get(address, "/run?cmd=getname") == "OK" &&
                isFirmwareInfo(get(address, "/info.json"))) "McLighting" else null
            else -> if (isLoginPage(get(address, "/login.html"))) "McLighting" else null
        }
        return name?.let { DevListItem(it, address, "", lastSeen = System.currentTimeMillis()) }
    }

    private fun isFirmwareInfo(body: String?): Boolean {
        if (body == null) return false
        return try {
            val info = JsonParser().parse(body).asJsonObject
            info.get("firmware")?.asString == "McLightingIDF" &&
                info.get("api_version")?.asInt == 1
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun isLoginPage(body: String?) = body != null &&
        "class=\"brand-product\">McLighting</span>" in body &&
        "id=\"lgpsw\"" in body && "src=\"js/site.js\"" in body &&
        "class=\"login-page\"" in body && "id=\"login_btn\"" in body &&
        "aria-label=\"Exeland Lab\"" in body

    private data class HttpReply(val code: Int, val body: String)

    private suspend fun get(address: String, path: String) = request(address, path, 16384).body.trim()

    private suspend fun request(address: String, path: String, maxBytes: Int): HttpReply =
        withTimeoutOrNull(1500) {
            suspendCancellableCoroutine { continuation ->
                val request = Request.Builder().url("http://$address$path").header("Connection", "close").build()
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            log("$address$path: ${e.javaClass.simpleName}", e)
                            val failure = when (e) {
                                is SessionException -> ProbeFailure.BINDING
                                is java.net.SocketTimeoutException -> ProbeFailure.TIMEOUT
                                is java.net.SocketException -> if ("Binding socket to network" in e.message.orEmpty())
                                    ProbeFailure.BINDING else ProbeFailure.NETWORK
                                is java.net.ConnectException -> if ("ECONNREFUSED" in e.message.orEmpty())
                                    ProbeFailure.NO_RESPONSE else ProbeFailure.NETWORK
                                else -> ProbeFailure.NETWORK
                            }
                            continuation.resumeWith(Result.failure(ProbeException(failure)))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use {
                                log("$address$path: HTTP ${it.code()}", null)
                                if (it.code() == 401 || it.code() == 403)
                                    throw ProbeException(ProbeFailure.AUTHORIZATION)
                                HttpReply(it.code(), if (it.code() != 200) ""
                                else {
                                    val source = it.body()?.source()
                                    if (source == null || source.request(maxBytes.toLong() + 1)) ""
                                    else source.readUtf8()
                                })
                            }
                        } catch (e: IOException) {
                            if (continuation.isActive) log("$address$path: response read failed", e)
                            val failure = (e as? ProbeException)?.failure ?: if (e is java.net.SocketTimeoutException)
                                ProbeFailure.TIMEOUT else ProbeFailure.NETWORK
                            continuation.resumeWith(Result.failure(ProbeException(failure)))
                            return
                        }
                        continuation.resume(result)
                    }
                })
            }
        } ?: run {
            log("$address$path: HTTP call deadline exceeded", null)
            throw ProbeException(ProbeFailure.TIMEOUT)
        }
}
