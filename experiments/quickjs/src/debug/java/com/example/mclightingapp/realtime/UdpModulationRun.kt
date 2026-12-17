package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.example.mclightingapp.formatIpv4
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal suspend fun QuickJs.loadUdpPcm(
    asset: (String) -> String, options: String, rate: Int,
    now: () -> Double, send: (String, Double?) -> Boolean
) {
    loadLocalModules(asset)
    addModule("v1/audio_udp_controller.mjs", asset("v1/audio_udp_controller.mjs"))
    function("udpNow") { _: Array<Any?> -> now() }
    function("udpSubmit") { args: Array<Any?> ->
        val json = args.getOrNull(0) as? String
        val port = (args.getOrNull(1) as? Number)?.toDouble()
        val expires = args.getOrNull(2)
        json != null && port == MODULATION_UDP_PORT.toDouble() &&
            (expires == null || expires is Number) && send(json, expires?.toDouble())
    }
    evaluate<Unit>(asset("udp-pcm.mjs"), asModule = true)
    evaluate<Unit>("udpConfigure($options, $rate)")
}

internal interface PcmUdpRun : AutoCloseable {
    suspend fun load(runtime: QuickJs, asset: (String) -> String)
    suspend fun run(runtime: QuickJs, started: () -> Unit)
    suspend fun metrics(runtime: QuickJs)
    fun received(atMs: Long)
}

internal class UdpModulationRun(
    private val context: Context, private val rate: Int, private val options: String,
    private val password: String?, private val expectedDevice: Pair<String, String>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit
) : PcmUdpRun {
    private val now = SystemClock::elapsedRealtime
    private fun nowPrecise() = SystemClock.elapsedRealtimeNanos() / 1e6
    private val socket = AtomicReference<DatagramSocket>()
    private val stopped = AtomicBoolean(false)
    @Volatile private var lastPcm: Long? = null
    private var sender: UdpDatagramSender? = null
    private val baseSpeed = JsonParser().parse(options).asJsonObject["fixedSpeed"].asInt

    init {
        require(rate in setOf(10, 25, 50) && baseSpeed in 0..255)
    }

    override suspend fun load(runtime: QuickJs, asset: (String) -> String) {
        runtime.loadUdpPcm(asset, options, rate, ::nowPrecise) { json, expires ->
            sender?.send(json, expires) == true
        }
    }

    override suspend fun run(runtime: QuickJs, started: () -> Unit) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        var reason = "Controller route unavailable"
        val invalidated = AtomicBoolean(false)
        try {
            if (stopped.get()) return
            val selected = openSelectedRealtimeRoute(context, expectedDevice) {
                invalidated.set(true)
                socket.get()?.close()
            } ?: return
            selected.use {
                DatagramSocket(null).use { datagram ->
                    socket.set(datagram)
                    if (stopped.get()) return
                    if (!selected.current()) {
                        reason = "Controller route changed"
                        return
                    }
                    selected.route.socketNetwork?.bindSocket(datagram)
                    val host = formatIpv4(selected.address)
                    val output = UdpDatagramSender(datagram, InetSocketAddress(host, MODULATION_UDP_PORT),
                        ::nowPrecise) {
                        !stopped.get() && lastPcm?.let { now() - it < 250 } == true && selected.current()
                    }
                    sender = output
                    val client = RealtimeControlClient(
                        HttpUrl.Builder().scheme("http").host(host).build(), selected.id,
                        selected.route.client(selected.manager), selected.current, rate, now,
                        onActive = onActive
                    )
                    val end = client.runUdp(password, baseSpeed, { lastPcm }, output::close,
                        start = { receipt ->
                            runtime.evaluate<Unit>("udpStart($receipt)")
                            started()
                        },
                        tick = { runtime.evaluate<String?>("udpTick()") },
                        onServer = { LocalModulationStatus.request = it }
                    )
                    reason = if (end == RealtimeControlClient.End.UNSUPPORTED) "Controller does not support UDP modulation"
                    else end.captureError() ?: "UDP session ended"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reason = if (invalidated.get()) "Controller route changed" else "UDP transport failed"
        } finally {
            socket.getAndSet(null)?.close()
            sender?.let { LocalModulationStatus.transport = it.summary() }
            sender = null
            realtimeOwner.unlock()
            if (!stopped.get() && currentCoroutineContext().isActive) onStop(reason)
        }
    }

    override suspend fun metrics(runtime: QuickJs) {
        val snapshot = JsonParser().parse(runtime.evaluate<String>("udpMetrics()")).asJsonObject
        val c = snapshot.getAsJsonObject("stats").getAsJsonObject("speed")
        LocalModulationStatus.metrics = "PCM ${snapshot["blocks"]}, FFT ${snapshot["windows"]}, " +
            "accents ${snapshot["accents"]}\nPULSE: ${c["formed"]} formed, ${c["handedOff"]} handed off, " +
            "${c["sent"]} sent by socket, ${c["dropped"]} dropped, ${c["sendFailed"]} local failures"
        sender?.let { LocalModulationStatus.transport = it.summary() }
    }

    override fun received(atMs: Long) {
        lastPcm = atMs
    }

    override fun close() {
        stopped.set(true)
        socket.get()?.close()
    }
}
